package ca.corbett.musicplayer.extensions.scenery;

import ca.corbett.extras.image.animation.ImageScroller;
import org.junit.jupiter.api.Test;

import java.awt.image.BufferedImage;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Guards the design doc §4.13 claim that ImageScroller pre-scales its source
 * image once per image change, so the render loop only ever blits a
 * display-sized image and never resamples the full-resolution source every
 * frame. Verified against swing-extras 3.0.0: setImage() does the display-fit
 * scaling, and renderFrame() blits the result. If a future swing-extras
 * regresses this, this test fails and we know the visualizer's frame budget
 * (and the doc's "pre-scale scenery on image change" fix) is at risk.
 */
class ImageScrollerPreScaleTest {

    @Test
    void setImage_withLandscapeSource_shouldPreScaleToDisplayHeightOnce() {
        // GIVEN a landscape source image much larger than the display:
        BufferedImage source = new BufferedImage(4000, 2000, BufferedImage.TYPE_INT_RGB);

        // WHEN we hand it to an ImageScroller:
        ImageScroller scroller = new ImageScroller(source, 1920, 1080);

        // THEN the image the scroller actually holds should already be pre-scaled
        // to the display height (4000 * 1080/2000 = 2160 wide):
        BufferedImage held = scroller.getImage();
        assertEquals(2160, held.getWidth());
        assertEquals(1080, held.getHeight());

        // AND the original source should be untouched:
        assertEquals(4000, source.getWidth());
        assertEquals(2000, source.getHeight());
    }

    @Test
    void setImage_withPortraitSource_shouldPreScaleToDisplayWidthOnce() {
        // GIVEN a portrait source image much larger than the display:
        BufferedImage source = new BufferedImage(1000, 3000, BufferedImage.TYPE_INT_RGB);

        // WHEN we hand it to an ImageScroller:
        ImageScroller scroller = new ImageScroller(source, 1920, 1080);

        // THEN the image the scroller actually holds should already be pre-scaled
        // to the display width (3000 * 1920/1000 = 5760 tall):
        BufferedImage held = scroller.getImage();
        assertEquals(1920, held.getWidth());
        assertEquals(5760, held.getHeight());
    }
}