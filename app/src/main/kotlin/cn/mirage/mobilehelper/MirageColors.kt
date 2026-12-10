package cn.mirage.mobilehelper

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

/**
 * Semantic surface, status, badge, and scrim colors provided by [MirageTheme] so feature
 * composables do not hardcode raw hex [Color] literals.
 */
@Immutable
internal data class MirageSemanticColors(
    val transferCardBackground: Color,
    val transferCardBorder: Color,
    val transferSuccess: Color,
    val transferSuccessText: Color,
    val transferSending: Color,
    val transferErrorBadge: Color,
    val transferFailedTile: Color,
    val transferActiveTile: Color,
    val transferTrack: Color,
    val transferTrackStroke: Color,
    val sheetGroupSurface: Color,
    val heroMatte: Color,
    val heroScrimBottom: Color,
    val badgeSuccess: Color,
    val badgeInfo: Color,
    val badgeNeutral: Color,
    val badgeDark: Color,
    val videoOverlaySurface: Color,
    val previewMatte: Color,
    val previewCropMask: Color,
    val headerPillSurface: Color,
    val queuePausedTile: Color,
    val queuePausedTint: Color,
    val queueConvertTile: Color,
    val queueConvertTint: Color,
    val queueBakeTile: Color,
    val queueBakeTint: Color,
    val queueDestructiveFill: Color,
) {
    companion object {
        val Light = MirageSemanticColors(
            transferCardBackground = Color(0xF5F4F6FA),
            transferCardBorder = Color(0xFFD6DDE7),
            transferSuccess = Color(0xFF22C552),
            transferSuccessText = Color(0xFF1EB44C),
            transferSending = Color(0xFF1F6AE5),
            transferErrorBadge = Color(0xFFDF3B3B),
            transferFailedTile = Color(0xFFF6DDDD),
            transferActiveTile = Color(0xFFD8E2F4),
            transferTrack = Color(0xFFDCE0E6),
            transferTrackStroke = Color(0x1E000000),
            sheetGroupSurface = Color(0xFFF4F6FA),
            heroMatte = Color(0xFF161923),
            heroScrimBottom = Color(0x8A000000),
            badgeSuccess = Color(0xCC1E9E52),
            badgeInfo = Color(0xCC2258CC),
            badgeNeutral = Color(0x9E000000),
            badgeDark = Color(0xAD000000),
            videoOverlaySurface = Color(0xEE17171A),
            previewMatte = Color(0xFF14161A),
            previewCropMask = Color(0x55000000),
            headerPillSurface = Color(0x24FFFFFF),
            queuePausedTile = Color(0xFFFEF3C7),
            queuePausedTint = Color(0xFFB45309),
            queueConvertTile = Color(0xFFEDE9FE),
            queueConvertTint = Color(0xFF6D28D9),
            queueBakeTile = Color(0xFFFFEDD5),
            queueBakeTint = Color(0xFFC2410C),
            queueDestructiveFill = Color(0xFFFDECEC),
        )

        val Dark = MirageSemanticColors(
            transferCardBackground = Color(0xF522252E),
            transferCardBorder = Color(0xFF393E4D),
            transferSuccess = Color(0xFF34D066),
            transferSuccessText = Color(0xFF4ADE80),
            transferSending = Color(0xFF4C8DFF),
            transferErrorBadge = Color(0xFFE55B5B),
            transferFailedTile = Color(0xFF42272A),
            transferActiveTile = Color(0xFF28344B),
            transferTrack = Color(0xFF353946),
            transferTrackStroke = Color(0x26FFFFFF),
            sheetGroupSurface = Color(0xFF242731),
            heroMatte = Color(0xFF10131B),
            heroScrimBottom = Color(0x8A000000),
            badgeSuccess = Color(0xCC1E9E52),
            badgeInfo = Color(0xCC2258CC),
            badgeNeutral = Color(0x9E000000),
            badgeDark = Color(0xAD000000),
            videoOverlaySurface = Color(0xEE17171A),
            previewMatte = Color(0xFF14161A),
            previewCropMask = Color(0x55000000),
            headerPillSurface = Color(0x24FFFFFF),
            queuePausedTile = Color(0xFF3E301B),
            queuePausedTint = Color(0xFFFBBF24),
            queueConvertTile = Color(0xFF2D2347),
            queueConvertTint = Color(0xFFA78BFA),
            queueBakeTile = Color(0xFF3F261A),
            queueBakeTint = Color(0xFFFB923C),
            queueDestructiveFill = Color(0xFF3B2226),
        )
    }
}

internal val LocalMirageColors = staticCompositionLocalOf { MirageSemanticColors.Light }
