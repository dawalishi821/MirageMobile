package cn.mirage.steam;

import static cn.mirage.steam.SteamLocale.tr;
import static in.dragonbra.javasteam.protobufs.steamclient.SteammessagesAuthSteamclient.EAuthSessionGuardType.k_EAuthSessionGuardType_DeviceCode;
import static in.dragonbra.javasteam.protobufs.steamclient.SteammessagesAuthSteamclient.EAuthSessionGuardType.k_EAuthSessionGuardType_DeviceConfirmation;
import static in.dragonbra.javasteam.protobufs.steamclient.SteammessagesAuthSteamclient.EAuthSessionGuardType.k_EAuthSessionGuardType_EmailCode;
import static in.dragonbra.javasteam.protobufs.steamclient.SteammessagesAuthSteamclient.EAuthSessionGuardType.k_EAuthSessionGuardType_EmailConfirmation;
import static in.dragonbra.javasteam.protobufs.steamclient.SteammessagesAuthSteamclient.EAuthSessionGuardType.k_EAuthSessionGuardType_None;

import in.dragonbra.javasteam.enums.EResult;
import in.dragonbra.javasteam.steam.authentication.AuthPollResult;
import in.dragonbra.javasteam.steam.authentication.AuthSession;
import in.dragonbra.javasteam.steam.authentication.AuthenticationException;
import in.dragonbra.javasteam.steam.authentication.CredentialsAuthSession;

import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;

/** All waits belong to one login attempt and run on its interruptible worker. */
final class SteamGuardFlow {
    private final CompletableFuture<Void> disconnected;
    private long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(5);

    SteamGuardFlow(CompletableFuture<Void> disconnected) { this.disconnected = disconnected; }

    <T> T await(CompletableFuture<T> operation, long maxMillis) throws Exception {
        try {
            CompletableFuture.anyOf(disconnected, operation).get(remaining(maxMillis), TimeUnit.MILLISECONDS);
            return operation.get();
        } finally {
            if (!operation.isDone()) {
                operation.cancel(true);
            }
        }
    }

    <T> T awaitRpc(CompletableFuture<T> operation) throws Exception {
        return awaitRpc(operation, null);
    }

    <T> T awaitRpc(CompletableFuture<T> operation, CompletableFuture<Boolean> choice) throws Exception {
        try {
            if (choice == null) {
                return await(operation, 40_000);
            }
            try {
                CompletableFuture.anyOf(disconnected, choice, operation).get(remaining(40_000), TimeUnit.MILLISECONDS);
                if (choice.isDone() && !operation.isDone()) {
                    return null;
                }
                if (disconnected.isDone()) {
                    disconnected.get();
                }
                return operation.get();
            } finally {
                if (!operation.isDone()) {
                    operation.cancel(true);
                }
            }
        } catch (ExecutionException | CancellationException error) {
            // JavaSteam cancels an individual job future when its internal RPC timer expires.
            // Account cancellation and disconnection must still leave this attempt immediately.
            if (!operation.isCancelled() || Thread.currentThread().isInterrupted()) {
                throw error;
            }
            if (disconnected.isDone()) {
                disconnected.get();
            }
            throw new TimeoutException();
        }
    }

    private long remaining(long maxMillis) throws TimeoutException {
        long left = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
        if (left <= 0) {
            throw new TimeoutException();
        }
        return Math.min(left, maxMillis);
    }

    AuthPollResult finish(AuthSession session, SteamCore.AuthUi ui, SteamCore.StateSink progress) throws Exception {
        long interval = intervalMillis(session.getPollingInterval());
        if (session instanceof CredentialsAuthSession credentials) {
            var methods = session.getAllowedConfirmations().stream()
                    .map(c -> c.getConfirmationType())
                    .toList();
            if (methods.isEmpty()) {
                throw new AuthenticationException("Missing confirmation method");
            }
            var first = methods.get(0);
            var codeType = methods.stream().filter(t -> t == k_EAuthSessionGuardType_DeviceCode
                    || t == k_EAuthSessionGuardType_EmailCode).findFirst().orElse(null);
            if (first == k_EAuthSessionGuardType_DeviceConfirmation
                    || first == k_EAuthSessionGuardType_EmailConfirmation) {
                boolean isDevice = first == k_EAuthSessionGuardType_DeviceConfirmation;
                AuthPollResult confirmed = awaitConfirmation(
                        session,
                        interval,
                        codeType == null ? null : ui,
                        progress,
                        isDevice
                                ? tr("正在等待 Steam 手机令牌确认…", "Waiting for Steam Mobile Authenticator confirmation…")
                                : tr("正在等待 Steam 邮件确认…", "Waiting for Steam email confirmation…"));
                if (confirmed != null) {
                    return confirmed;
                }
            } else if (first != k_EAuthSessionGuardType_None && codeType == null) {
                throw new AuthenticationException("Unsupported confirmation method");
            }
            if (first != k_EAuthSessionGuardType_None && codeType != null) {
                boolean email = codeType == k_EAuthSessionGuardType_EmailCode;
                try {
                    submitCode(incorrect -> ui.code(email ? "email" : "device",
                                    email ? tr("Steam 邮箱验证码", "Steam Email Guard Code")
                                    : tr("Steam 手机令牌验证码", "Steam Authenticator Code"), incorrect),
                            code -> credentials.sendSteamGuardCode(code, codeType),
                            email ? EResult.InvalidLoginAuthCode : EResult.TwoFactorCodeMismatch);
                    progress.update(
                            SteamCore.StatePhase.WAITING_RESULT,
                            tr("正在等待 Steam 返回登录结果…", "Waiting for Steam sign-in result…"));
                } catch (Exception error) {
                    if (error instanceof SteamLoginError || !SteamLoginError.timedOut(error)) {
                        throw error;
                    }
                    // The service may have received the code. Check the result before asking for another one.
                    progress.update(
                            SteamCore.StatePhase.CONFIRMING_TIMEOUT_RESULT,
                            tr("正在确认登录结果（验证码响应超时）…", "Confirming sign-in result (code submission timed out)…"));
                }
                deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
                try {
                    return poll(session::pollAuthSessionStatus, interval, null);
                } catch (Exception failure) {
                    throw new SteamLoginError(
                            tr("确认验证码后获取登录结果", "Completing sign-in after code verification"), failure);
                }
            }
        }
        return poll(session::pollAuthSessionStatus, interval, null);
    }

    private AuthPollResult awaitConfirmation(
            AuthSession session,
            long interval,
            SteamCore.AuthUi ui,
            SteamCore.StateSink progress,
            String statusMessage) throws Exception {
        progress.update(SteamCore.StatePhase.WAITING_CONFIRMATION, statusMessage);
        CompletableFuture<Boolean> choice = ui == null ? null : ui.confirm();
        try {
            return poll(session::pollAuthSessionStatus, interval, choice);
        } finally {
            if (choice != null) {
                choice.cancel(false);
            }
        }
    }

    interface CodeSender { CompletableFuture<?> send(String code) throws AuthenticationException; }

    void submitCode(Function<Boolean, CompletableFuture<String>> prompt,
                    CodeSender sender, EResult mismatch) throws Exception {
        boolean incorrect = false;
        while (true) {
            String code;
            try {
                code = await(prompt.apply(incorrect), Long.MAX_VALUE);
            } catch (TimeoutException expired) {
                throw new SteamLoginError(tr("等待输入验证码", "Waiting for verification code"), expired);
            }
            try {
                awaitRpc(sender.send(code));
                return;
            } catch (AuthenticationException failure) {
                if (failure.getResult() != mismatch) {
                    throw failure;
                }
                incorrect = true;
            } catch (ExecutionException error) {
                if (!(error.getCause() instanceof AuthenticationException failure)
                        || failure.getResult() != mismatch) {
                    throw error;
                }
                incorrect = true;
            }
        }
    }

    static long intervalMillis(float seconds) {
        return Math.max(1000L, Math.round(seconds * 1000d));
    }

    // A null return signals that the user selected the code fallback.
    <T> T poll(Callable<CompletableFuture<T>> request, long interval, CompletableFuture<Boolean> choice)
            throws Exception {
        int transientFailures = 0;
        while (true) {
            if (choice != null && choice.isDone()) {
                if (!choice.get()) {
                    return null;
                }
                choice = null;
            }
            try {
                T result = awaitRpc(request.call(), choice);
                if (result != null) {
                    return result;
                }
                if (choice != null && choice.isDone()) {
                    if (!choice.get()) {
                        return null;
                    }
                    choice = null;
                    continue;
                }
                transientFailures = 0;
            } catch (Exception error) {
                if (disconnected.isDone() || !SteamLoginError.retryable(error) || ++transientFailures > 2) {
                    throw error;
                }
            }
            var wake = choice == null ? disconnected : CompletableFuture.anyOf(disconnected, choice);
            try {
                wake.get(remaining(interval), TimeUnit.MILLISECONDS);
            } catch (TimeoutException elapsed) {
                remaining(interval);
            }
        }
    }
}
