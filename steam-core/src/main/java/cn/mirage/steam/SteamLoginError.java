package cn.mirage.steam;

import static cn.mirage.steam.SteamLocale.tr;

import in.dragonbra.javasteam.enums.EResult;
import in.dragonbra.javasteam.steam.authentication.AuthenticationException;
import in.dragonbra.javasteam.steam.steamclient.AsyncJobFailedException;

import java.io.EOFException;
import java.io.IOException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.security.GeneralSecurityException;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;
import javax.net.ssl.SSLException;

/** Only allowlisted error categories may leave the authentication worker. */
public final class SteamLoginError extends IOException {
    private static final int MAX_CAUSE_DEPTH = 12;

    private final EResult result;

    public SteamLoginError(String phase, Throwable error) {
        super(phase + tr("：", ": ") + category(error));
        this.result = null;
    }

    public SteamLoginError(EResult result) {
        super(tr("Steam 会话登录失败（", "Steam session sign-in failed (") + result.name() + tr("）", ")"));
        this.result = result;
    }

    public static String describe(Throwable error) {
        Throwable current = error;
        for (int depth = 0; current != null && depth < MAX_CAUSE_DEPTH; depth++, current = current.getCause()) {
            if (current instanceof SteamLoginError) {
                return current.getMessage();
            }
            if (current instanceof AuthenticationException) {
                return tr("Steam 登录失败：", "Steam sign-in failed: ") + category(current);
            }
        }
        return tr("Steam 登录失败：", "Steam sign-in failed: ") + category(error);
    }

    static boolean timedOut(Throwable error) {
        while (error instanceof ExecutionException || error instanceof CompletionException) {
            error = error.getCause();
        }
        return error instanceof TimeoutException
                || error instanceof SocketTimeoutException
                || (error instanceof AuthenticationException auth && auth.getResult() == EResult.Timeout);
    }

    static boolean isCredentialInvalid(Throwable error) {
        Throwable current = error;
        for (int depth = 0; current != null && depth < MAX_CAUSE_DEPTH; depth++, current = current.getCause()) {
            EResult result = current instanceof AuthenticationException auth ? auth.getResult()
                    : current instanceof SteamLoginError fail ? fail.result : null;
            if (result != null) {
                return switch (result) {
                    case InvalidPassword,
                            Expired,
                            Revoked,
                            AccessDenied,
                            AccountDisabled,
                            AccountLogonDenied,
                            AccountLoginDeniedNeedTwoFactor,
                            InvalidLoginAuthCode,
                            TwoFactorCodeMismatch,
                            FileNotFound -> true;
                    default -> false;
                };
            }
        }
        return false;
    }

    static boolean retryable(Throwable error) {
        if (timedOut(error)) {
            return true;
        }
        Throwable current = error;
        for (int depth = 0; current != null && depth < MAX_CAUSE_DEPTH; depth++, current = current.getCause()) {
            EResult result = current instanceof AuthenticationException auth ? auth.getResult()
                    : current instanceof SteamLoginError fail ? fail.result : null;
            if (result != null) {
                return switch (result) {
                    case Busy, ServiceUnavailable, TryAnotherCM, NoConnection, Timeout -> true;
                    default -> false;
                };
            }
            if (current instanceof SocketException
                    || current instanceof SocketTimeoutException
                    || current instanceof UnknownHostException
                    || current instanceof SSLException
                    || current instanceof EOFException
                    || current instanceof TimeoutException
                    || current instanceof AsyncJobFailedException) {
                return true;
            }
        }
        // Generic non-EResult IOExceptions (e.g. "无法连接 Steam") are transient transport failures.
        return error instanceof IOException && !(error instanceof SteamLoginError);
    }

    private static String category(Throwable error) {
        Throwable current = error;
        for (int depth = 0; current != null && depth < MAX_CAUSE_DEPTH; depth++, current = current.getCause()) {
            if (current instanceof SteamLoginError) {
                return current.getMessage();
            }
            if (current instanceof AuthenticationException auth) {
                EResult result = auth.getResult();
                if (result == null) {
                    return tr("验证方式未能完成", "Verification could not be completed");
                }
                return switch (result) {
                    case Timeout -> tr("等待 Steam 响应超时", "Timed out waiting for Steam");
                    case Expired, FileNotFound -> tr("本次登录已过期，请重新登录", "Sign-in expired, please try again");
                    case InvalidPassword ->
                            tr("账号或密码未通过验证（InvalidPassword）", "Invalid account or password (InvalidPassword)");
                    case RateLimitExceeded, LimitExceeded ->
                            tr("请求频繁，请稍后重试（", "Too many requests, please try again later (")
                            + result.name() + tr("）", ")");
                    case AccountLogonDenied, AccountLoginDeniedNeedTwoFactor ->
                            tr("需要完成 Steam Guard 验证（", "Steam Guard verification required (")
                            + result.name() + tr("）", ")");
                    default -> tr("服务器返回 ", "Server returned ") + result.name();
                };
            }
            if (current instanceof TimeoutException || current instanceof SocketTimeoutException) {
                return tr("等待 Steam 响应超时，请检查网络后重试", "Timed out waiting for Steam, check your network and retry");
            }
            if (current instanceof SocketException || current instanceof UnknownHostException) {
                return tr("Steam 网络连接中断，请检查网络后重试", "Steam network connection lost, check your network and retry");
            }
            if (current instanceof GeneralSecurityException || current instanceof SecurityException) {
                return tr("本机加密初始化失败（", "Local encryption init failed (") + current.getClass()
                        .getSimpleName() + tr("）", ")");
            }
            if (current instanceof SteamCore.CredentialStoreException) {
                return current.getMessage();
            }
            if (current instanceof LinkageError) {
                return tr("登录组件不兼容（", "Incompatible sign-in component (") + current.getClass()
                        .getSimpleName() + tr("）", ")");
            }
            if (current instanceof CancellationException || current instanceof InterruptedException) {
                return tr("登录已取消", "Sign-in cancelled");
            }
        }
        return tr("连接或验证未完成，请重试", "Connection or verification incomplete, please retry");
    }
}
