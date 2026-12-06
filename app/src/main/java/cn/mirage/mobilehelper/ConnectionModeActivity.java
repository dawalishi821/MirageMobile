package cn.mirage.mobilehelper;

import android.content.Intent;
import android.os.Bundle;
import android.widget.LinearLayout;

/**
 * Mode chooser launched from the top connection banner: lets the user navigate to either Mirage Peer Sync
 * ({@link PeerSyncActivity}) or Wallpaper Engine MPKG transfer ({@link OfficialTransferActivity})
 * without stopping whichever service is currently active.
 */
public final class ConnectionModeActivity extends SimpleScreen {
    private MiuixSettingRow peerSyncRow;
    private MiuixSettingRow mpkgRow;
    private final Runnable syncObserver = this::renderModes;

    @Override
    BottomNavigation.Tab navigationTab() {
        return null;
    }

    @Override
    boolean showsConnectionBanner() {
        return false;
    }

    @Override
    boolean observesPairing() {
        return true;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        header(AppLocale.tr("连接与传输方式", "Connection Mode"));
        styleSettingsPage();

        LinearLayout modesGroup = settingsGroup(AppLocale.tr("选择传输方式", "Choose Sync Mode"));
        peerSyncRow = settingsRow(
                modesGroup,
                AppLocale.tr("Mirage 互传", "Mirage Peer Sync"),
                this::selectPeerSync);
        settingsDivider(modesGroup);
        mpkgRow = settingsRow(
                modesGroup,
                AppLocale.tr("Wallpaper Engine (MPKG)", "Wallpaper Engine (MPKG)"),
                this::selectMpkg);
    }

    @Override
    protected void onStart() {
        super.onStart();
        PeerSyncService.observeGlobal(syncObserver);
        renderModes();
    }

    @Override
    protected void onResume() {
        super.onResume();
        renderModes();
    }

    @Override
    protected void onStop() {
        PeerSyncService.removeGlobalObserver(syncObserver);
        super.onStop();
    }

    @Override
    void onPairingChanged(PairingService service) {
        renderModes();
    }

    private void renderModes() {
        if (peerSyncRow == null || mpkgRow == null || isDestroyed()) {
            return;
        }
        PeerSyncService peerSvc = PeerSyncService.activeInstance();
        boolean peerActive = peerSvc != null && peerSvc.isRunning();
        boolean mpkgActive = PairingService.isActiveService();
        int trustedCount = new SyncIdentityStore(this).list().size();

        if (peerActive) {
            peerSyncRow.setSummary(peerSvc.bannerStatus());
            peerSyncRow.setRightText(peerSvc.hasOnlineTrustedPeer()
                    ? AppLocale.tr("已连接", "Connected")
                    : AppLocale.tr("运行中", "Running"));
        } else {
            peerSyncRow.setSummary(AppLocale.trf(
                    "已信任 %d 台设备 · 支持原版壁纸双向互传",
                    "%d trusted device(s) · Bidirectional original sync",
                    trustedCount));
            peerSyncRow.setRightText("");
        }

        if (mpkgActive) {
            PairingService svc = PairingService.activeInstance();
            boolean connected = svc != null && svc.hasConnectedDevice();
            mpkgRow.setSummary(svc != null ? svc.status() : "");
            mpkgRow.setRightText(connected
                    ? AppLocale.tr("已连接", "Connected")
                    : AppLocale.tr("运行中", "Running"));
        } else {
            mpkgRow.setSummary(AppLocale.tr(
                    "通过 Wi-Fi 与 Wallpaper Engine 配对并传输 MPKG",
                    "Pair over Wi-Fi and send MPKG to Wallpaper Engine"));
            mpkgRow.setRightText("");
        }
    }

    private void selectPeerSync() {
        startActivity(new Intent(this, PeerSyncActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT));
        finish();
    }

    private void selectMpkg() {
        startActivity(new Intent(this, OfficialTransferActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT));
        finish();
    }
}
