package cn.mirage.mobilehelper

/**
 * App-wide type scale in sp. Every text size in the UI should come from here so the hierarchy
 * stays consistent and scales together with the system font size.
 *
 * CAPTION is the floor: nothing in the interface is drawn smaller than 12 sp.
 */
internal object MirageType {
    /** Pairing PINs and other large numeric readouts. */
    const val DISPLAY = 36f
    /** Hero numbers and large page titles. */
    const val LARGE_TITLE = 28f
    /** Wallpaper titles on detail screens, dialog and section titles, brand wordmark. */
    const val TITLE = 20f
    /** Emphasized row titles and in-bar titles. */
    const val HEADLINE = 17f
    /** Default reading text. */
    const val BODY = 16f
    /** Row summaries, tile captions, buttons, secondary paragraphs. */
    const val SUBHEAD = 14f
    /** Section headers, metadata, status strips. */
    const val FOOTNOTE = 13f
    /** Tab labels, badges, fine print. Minimum size. */
    const val CAPTION = 12f
}
