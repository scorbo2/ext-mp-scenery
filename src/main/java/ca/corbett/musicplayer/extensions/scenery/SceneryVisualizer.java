package ca.corbett.musicplayer.extensions.scenery;

import ca.corbett.extras.image.animation.AnimatedTextRenderer;
import ca.corbett.extras.image.animation.ImageAnimator;
import ca.corbett.extras.image.animation.ImageScroller;
import ca.corbett.extras.properties.AbstractProperty;
import ca.corbett.extras.properties.BooleanProperty;
import ca.corbett.extras.properties.DecimalProperty;
import ca.corbett.extras.properties.EnumProperty;
import ca.corbett.extras.properties.FontProperty;
import ca.corbett.extras.properties.ListProperty;
import ca.corbett.extras.properties.PropertiesManager;
import ca.corbett.musicplayer.AppConfig;
import ca.corbett.musicplayer.actions.ReloadUIAction;
import ca.corbett.musicplayer.ui.UIReloadable;
import ca.corbett.musicplayer.ui.VisualizationManager;
import ca.corbett.musicplayer.ui.VisualizationTrackInfo;
import ca.corbett.musicplayer.ui.VisualizationWindow;
import ca.corbett.musicplayer.ui.VisualizerContext;

import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

public class SceneryVisualizer extends VisualizationManager.Visualizer implements UIReloadable {

    private static final Logger log = Logger.getLogger(SceneryVisualizer.class.getName());

    public static final String NAME = "Scenery";

    /** A pixel margin to the left and right of the companion and text area **/
    private static final int MARGIN = 100;

    /** How long, in milliseconds, to leave a message up **/
    private static final int BASE_COMMENT_TIME_MS = 8888;

    private ImageScroller imageScroller;
    private SceneryLoadWorker sceneryLoadWorker;
    private AnimatedTextRenderer textRenderer;
    private ImageAnimator textAnimator;
    private ImageAnimator companionAnimator;

    // Companion props:
    private Companion companion;
    private SceneryImage scenery;
    private boolean announceTrackChange;
    private boolean allowStyleOverride;
    private boolean mixChatChatWithResponses;
    private Font defaultFont;
    private Color defaultBg;
    private Color defaultFg;
    private SceneryExtension.CommentaryInterval commentaryInterval;
    private float textOpacity;
    private boolean rotateCompanions;
    private SceneryExtension.Chattiness chattiness;

    private SceneryExtension.SceneryInterval sceneryInterval;
    /**
     * Defaults to empty so that a failed reloadUI() (early return on a property
     * type mismatch) can never hand a null tag list down to the load worker:
     */
    private List<String> preferredSceneryTags = List.of();

    private int displayWidth;
    private int displayHeight;
    private int textX;
    private int textWidth;

    // State vars:
    boolean isTrackAnnounced;
    /** Monotonic (nanoTime) timestamps throughout - see initialize() and design doc §4.5: */
    long lastCommentTime;
    long lastSceneryChangeTime;
    boolean isCommentingNow;
    String artist;
    String track;
    Font effectiveFont;
    Color effectiveTextFg;
    Color effectiveTextBg;
    boolean isFirstFrame;
    ThreadLocalRandom rand;

    public SceneryVisualizer() {
        super(NAME);
    }

    @Override
    public void initialize(int width, int height) {
        rand = ThreadLocalRandom.current();
        displayWidth = width;
        displayHeight = height;
        artist = "N/A";
        track = "N/A";
        isFirstFrame = true;

        // Text width is the display width minus a margin on either side minus the width of the companion image:
        textWidth = displayWidth - SceneryExtension.IMAGE_MAX_DIM - (MARGIN*2);

        // I want a slightly larger margin on the right side:
        textWidth -= 50;

        // Text left edge is just to the right of the companion image:
        textX = MARGIN + SceneryExtension.IMAGE_MAX_DIM;

        // Register for UI updates so we can reload our props if they change while we're running:
        ReloadUIAction.getInstance().registerReloadable(this);

        // And force a load now so we have the latest settings:
        reloadUI();

        // Background scenery (design doc §3.8/§4.13): loading - JSON parsing,
        // file I/O and image decoding - happens on a background worker, never on
        // this thread. The first load is requested here; renderFrame() shows a
        // plain backdrop until the first completed SceneryImage arrives, at which
        // point the ImageScroller is created (or updated) on this thread:
        if (sceneryLoadWorker != null) {
            sceneryLoadWorker.shutdown(); // defensive: initialize() can follow a previous run
        }
        if (imageScroller != null) {
            imageScroller.stop(); // a previous run left a stopped (and flushed) scroller behind
            imageScroller = null;
        }
        sceneryLoadWorker = new SceneryLoadWorker(SceneryExtension.sceneryLoader);
        sceneryLoadWorker.start();
        sceneryLoadWorker.requestLoad(preferredSceneryTags);

        // Text window:
        textRenderer = new AnimatedTextRenderer(textWidth, 350, "", 16, effectiveFont, effectiveTextFg, effectiveTextBg);
        textAnimator = new ImageAnimator(textRenderer.getBuffer(), textX, displayHeight + 100, textX, displayHeight + 100, 777, 1.0, ImageAnimator.EasingType.EASE_IN_OUT, 0.2);
        textAnimator.setTransparency(textOpacity);

        // Companion:
        companionAnimator = new ImageAnimator(companion.getRandomImage(effectiveTextBg), -500, height - 500, -100, height - 500, 777, 1.0, ImageAnimator.EasingType.EASE_IN_OUT, 0.2);

        // This might be a bit rude, but let's switch the text overlay off if it's on.
        // (user can always hit "i" to bring it back; we won't muck with it again)
        if (VisualizationWindow.getInstance().isTextOverlayEnabled()) {
            VisualizationWindow.getInstance().toggleTextOverlayEnabled();
        }

        // Design doc §4.5: all pacing is measured off the monotonic clock, so system
        // clock adjustments (NTP sync, the user changing the time) can't stretch or
        // compress our comment and scenery schedules. Offsetting lastCommentTime into
        // the past forces an immediate first comment and stays "old enough" even
        // though nanoTime()'s origin is unspecified (same pattern as MusicPlayer
        // Issue #129):
        lastCommentTime = System.nanoTime() - TimeUnit.HOURS.toNanos(1);
        lastSceneryChangeTime = System.nanoTime();
        // Note: imageScroller stays null and scenery keeps whatever value it had (if
        // any) until the first worker result arrives; see renderFrame() and applyScenery().
    }

    @Override
    public void renderFrame(VisualizerContext context) {

        Graphics2D g = context.getGraphics();
        VisualizationTrackInfo trackInfo = context.getTrackInfo();

        // Design doc §3.8/§4.13: scenery is loaded on a background worker. Pick up
        // any finished result here, so all state mutation (and all Graphics2D use)
        // stays on this render thread:
        SceneryImage completedScenery = sceneryLoadWorker.pollCompleted();
        if (completedScenery != null) {
            applyScenery(completedScenery);
        }

        // Monotonic "now" for this frame (design doc §4.5). Elapsed times are
        // converted back to milliseconds so the interval enums stay unchanged:
        long nowNanos = context.getFrameTimeNanos();
        long timeSinceLastMessage = (nowNanos - lastCommentTime) / 1_000_000;
        long timeSinceLastSceneryChange = (nowNanos - lastSceneryChangeTime) / 1_000_000;

        // Look for track changes and make note of artist and track for text substitution:
        if (trackInfo != null) {
            if (! artist.equalsIgnoreCase(trackInfo.getArtist()) ||
                ! track.equalsIgnoreCase(trackInfo.getTitle())) {
                isTrackAnnounced = false;

                // Hard cancel any comment that was in progress and reset for the track announcement:
                isCommentingNow = false;
                textAnimator.setPosition(textX, displayHeight + 100);
                companionAnimator.setPosition(-500, displayHeight - 500);
            }
            artist = trackInfo.getArtist();
            track = trackInfo.getTitle();
        }

        // Render background scenery image. Until the very first scenery has finished
        // loading (loading is async now - design doc §3.8), show a plain backdrop
        // instead of blocking this thread on file I/O:
        if (imageScroller != null) {
            imageScroller.renderFrame(g);
        }
        else {
            g.setColor(Color.BLACK);
            g.fillRect(0, 0, context.getWidth(), context.getHeight());
        }

        // Change the scenery if the track has changed and we are in SceneryInterval.TRACK:
        if (sceneryInterval == SceneryExtension.SceneryInterval.TRACK && ! isTrackAnnounced && ! isFirstFrame && trackInfo != null) {
            requestSceneryChange(nowNanos);
        }

        // Announce the track if it hasn't been done yet:
        if (! isTrackAnnounced && ! isCommentingNow && trackInfo != null && announceTrackChange) {
            if (rotateCompanions) {
                setCompanion(SceneryExtension.companionLoader.getRandom());
            }
            beginComment(companion.getRandomTrackChangeMessage(), trackInfo, nowNanos);
            isTrackAnnounced = true;
        }

        // Look for a conversation trigger:
        else if (! isCommentingNow && timeSinceLastMessage > commentaryInterval.getIntervalMs()) {
            if (rotateCompanions) {
                setCompanion(SceneryExtension.companionLoader.getRandom());
            }

            // Does the companion have something to say about this artist, track, or scenery image?
            // (scenery may still be null while the very first load is in flight):
            List<String> sceneryTags = (scenery != null) ? scenery.getTags() : List.of();
            List<String> responses = companion.getAllMatchingResponses(artist, track, sceneryTags);

            // If nothing matched, OR if "include chit-chat" is selected, also add random chit-chat messages:
            if (responses.isEmpty() || mixChatChatWithResponses) {

                // If we're mixing chit-chat in with trigger responses, obey the
                // chattiness level configured in app props:
                boolean includeChitChat = true;
                if (! responses.isEmpty()) {
                    int diceRoll = rand.nextInt(SceneryExtension.Chattiness.VERY_HIGH.getAmount() + 1);
                    includeChitChat = chattiness.getAmount() >= diceRoll;
                }

                if (includeChitChat) {
                    responses.addAll(companion.getAllIdleChatter());
                }
            }

            // Pick any random entry from this list and go with it:
            if (! responses.isEmpty()) {
                beginComment(responses.get(rand.nextInt(responses.size())), trackInfo, nowNanos);
            }

            // If the companion had nothing to say, just skip (ideally this shouldn't happen... the companion needs more triggers!)
            else {
                log.info("SceneryVisualizer: the companion had no response and no chatter! (add more dialog to this companion to avoid this!)");
            }
        }

        // Remove companion if a message has been up for a certain time:
        else if (isCommentingNow && timeSinceLastMessage > BASE_COMMENT_TIME_MS) {
            companionAnimator.setDestination(-500, displayHeight - 500);
            textAnimator.setDestination(textX, displayHeight + 100);
            isCommentingNow = false;
        }

        // If "always announce track change" is off, just consider it done even though it wasn't:
        if (! announceTrackChange) {
            isTrackAnnounced = true;
        }

        // Swap scenery if it's time:
        if (sceneryInterval != SceneryExtension.SceneryInterval.TRACK &&
            timeSinceLastSceneryChange > sceneryInterval.getIntervalMs()) {
            // TODO a transition might be nice instead of just a hard cut to the new one...
            requestSceneryChange(nowNanos);
        }

        companionAnimator.renderFrame(g);
        textRenderer.updateTextAnimation();
        textAnimator.setImage(textRenderer.getBuffer());
        textAnimator.renderFrame(g);

        isFirstFrame = false; // this is just to prevent scenery swap on the very first render
    }

    @Override
    public void stop() {
        // Shut the scenery worker down first: it may be mid-load, and design doc
        // §4.8 says not to flush images a loader is still using. shutdown() lets an
        // in-flight load finish but never publishes its result:
        if (sceneryLoadWorker != null) {
            sceneryLoadWorker.shutdown();
        }
        if (imageScroller != null) {
            imageScroller.stop();
        }
        if (textRenderer != null) {
            textRenderer.dispose();
        }

        // Stop listening for UI updates now:
        ReloadUIAction.getInstance().unregisterReloadable(this);
    }

    @Override
    public void reloadUI() {
        PropertiesManager manager = AppConfig.getInstance().getPropertiesManager();
        AbstractProperty chooserProp = manager.getProperty(SceneryExtension.PROP_COMPANION);
        AbstractProperty announceTrackChangeProp = manager.getProperty(SceneryExtension.PROP_ANNOUNCE_TRACK);
        AbstractProperty commentaryIntervalProp = manager.getProperty(SceneryExtension.PROP_COMMENT_INTERVAL);
        AbstractProperty styleOverrideProp = manager.getProperty(SceneryExtension.PROP_STYLE_OVERRIDE);
        AbstractProperty mixChitChatProp = manager.getProperty(SceneryExtension.PROP_MIX_CHIT_CHAT);
        AbstractProperty defaultStyleProp = manager.getProperty(SceneryExtension.PROP_DEFAULT_FONT);
        AbstractProperty transparencyProp = manager.getProperty(SceneryExtension.PROP_TRANSPARENCY);
        AbstractProperty sceneryIntervalProp = manager.getProperty(SceneryExtension.PROP_SCENERY_INTERVAL);
        AbstractProperty rotateCompanionsProp = manager.getProperty(SceneryExtension.PROP_COMPANION_ROTATE);
        AbstractProperty chattinessProp = manager.getProperty(SceneryExtension.PROP_CHATTINESS_LEVEL);
        AbstractProperty sceneryTagsProp = manager.getProperty(SceneryExtension.PROP_SCENERY_TAGS);

        if (! (chooserProp instanceof CompanionChooserProperty) ||
            ! (announceTrackChangeProp instanceof BooleanProperty) ||
            ! (commentaryIntervalProp instanceof EnumProperty) ||
            ! (styleOverrideProp instanceof BooleanProperty) ||
            ! (mixChitChatProp instanceof BooleanProperty) ||
            ! (defaultStyleProp instanceof FontProperty) ||
            ! (transparencyProp instanceof DecimalProperty) ||
            ! (sceneryIntervalProp instanceof EnumProperty) ||
            ! (rotateCompanionsProp instanceof BooleanProperty) ||
            ! (chattinessProp instanceof EnumProperty) ||
            ! (sceneryTagsProp instanceof ListProperty)) {
            log.severe("SceneryVisualizer: our properties are of the wrong type!");
            return;
        }

        companion = ((CompanionChooserProperty)chooserProp).getSelectedItem();
        announceTrackChange = ((BooleanProperty)announceTrackChangeProp).getValue();
        allowStyleOverride = ((BooleanProperty)styleOverrideProp).getValue();
        mixChatChatWithResponses = ((BooleanProperty)mixChitChatProp).getValue();
        defaultFont = ((FontProperty)defaultStyleProp).getFont();
        defaultBg = ((FontProperty)defaultStyleProp).getBgColor();
        defaultFg = ((FontProperty)defaultStyleProp).getTextColor();
        textOpacity = (float)((DecimalProperty)transparencyProp).getValue();
        rotateCompanions = ((BooleanProperty)rotateCompanionsProp).getValue();

        setCompanion(companion);

        // We can't use instanceof to pre-check these class casts because of type erasure, but eh, it'll be fine.
        //noinspection unchecked
        commentaryInterval = ((EnumProperty<SceneryExtension.CommentaryInterval>)commentaryIntervalProp).getSelectedItem();
        //noinspection unchecked
        sceneryInterval = ((EnumProperty<SceneryExtension.SceneryInterval>)sceneryIntervalProp).getSelectedItem();
        //noinspection unchecked
        chattiness = ((EnumProperty<SceneryExtension.Chattiness>)chattinessProp).getSelectedItem();
        //noinspection unchecked
        preferredSceneryTags = ((ListProperty<String>)sceneryTagsProp).getSelectedItems();
    }

    private void setCompanion(Companion companion) {
        this.companion = companion;

        Font font = defaultFont;
        Color fg = defaultFg;
        Color bg = defaultBg;

        // If overrides are enabled and this companion supplies them, use them:
        if (allowStyleOverride && companion.getFont() != null) {
            font = companion.getFont();
        }
        if (allowStyleOverride && companion.getTextColor() != null) {
            fg = companion.getTextColor();
        }
        if (allowStyleOverride && companion.getTextBgColor() != null) {
            bg = companion.getTextBgColor();
        }
        effectiveFont = font;
        effectiveTextFg = fg;
        effectiveTextBg = bg;

        // Update the text renderer if it has been created:
        if (textRenderer != null) {
            textRenderer.setFont(effectiveFont);
            textRenderer.setTextColor(effectiveTextFg);
            textRenderer.setBackgroundColor(effectiveTextBg);
        }
    }

    private void beginComment(String comment, VisualizationTrackInfo trackInfo, long nowNanos) {
        if (trackInfo != null) {
            // Do substitutions for ${artist}, ${track}, and ${album}:
            comment = comment.replaceAll("\\$\\{artist}", trackInfo.getArtist());
            comment = comment.replaceAll("\\$\\{track}", trackInfo.getTitle());
            comment = comment.replaceAll("\\$\\{album}", trackInfo.getAlbum());
        }

        isCommentingNow = true;
        // Give time to read longer messages; 1 extra second per 40 chars or so.
        // Measured off the monotonic clock (design doc §4.5) so system clock
        // changes can't stretch or shorten the display time:
        lastCommentTime = nowNanos + TimeUnit.MILLISECONDS.toNanos(comment.length() * 25L);
        companionAnimator.setImage(companion.getRandomImage(effectiveTextBg));
        companionAnimator.setDestination(textX - companionAnimator.getImage().getWidth(), displayHeight - 500);

        textRenderer.setText(comment);
        textAnimator.setDestination(textX, displayHeight - 450);
    }

    /**
     * Hands a scenery change request to the background worker (design doc
     * §3.8/§4.13). The timer is reset at request time - not when the load
     * completes - so a slow load can't cause the interval logic to re-request
     * every frame while the worker is busy.
     */
    private void requestSceneryChange(long nowNanos) {
        sceneryLoadWorker.requestLoad(preferredSceneryTags);
        lastSceneryChangeTime = nowNanos;
    }

    /**
     * Applies a completed SceneryImage on the render thread. The ImageScroller is
     * created on the first completion and updated thereafter; setImage() performs
     * the one-time display-fit pre-scale for each new image (design doc §4.13:
     * "pre-scale scenery on image change" - the scroll loop only ever blits an
     * already-scaled image, never resamples the full-resolution source per frame).
     */
    private void applyScenery(SceneryImage newScenery) {
        scenery = newScenery;
        BufferedImage image = newScenery.getRandomImage();
        if (imageScroller == null) {
            imageScroller = new ImageScroller(image, displayWidth, displayHeight);
        }
        else {
            imageScroller.setImage(image);
        }
    }
}
