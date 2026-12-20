package dev.aldis.endope.viewer.chrome

/** Where the viewer puts its controls around the picture. */
enum class ViewerLayout {
    /** The top bar across the top and the shutter row along the bottom. */
    Stacked,

    /** The status and settings in a column on the left and the shutter column on the right, beside the picture. */
    SideRails,
}

/** The width in dp of one side rail, with its padding. */
const val SIDE_RAIL_WIDTH_DP = 80f

/**
 * The layout for a viewer area of [widthDp] by [heightDp].
 *
 * The picture is fitted to the shorter side, so a wide area leaves black on both sides of it. The rails go there only
 * when each side has room for a whole rail; otherwise they would sit on the picture, and the stacked layout, whose bars
 * are thin, covers less of it. Portrait, a square area and a barely wide one are therefore all stacked.
 */
fun viewerLayoutFor(widthDp: Float, heightDp: Float): ViewerLayout =
    if (widthDp - heightDp >= 2 * SIDE_RAIL_WIDTH_DP) ViewerLayout.SideRails else ViewerLayout.Stacked
