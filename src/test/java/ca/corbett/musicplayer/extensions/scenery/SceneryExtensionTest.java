package ca.corbett.musicplayer.extensions.scenery;

import ca.corbett.extras.properties.AbstractProperty;
import ca.corbett.extras.properties.LabelProperty;
import ca.corbett.extras.properties.ListProperty;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * Regression tests for the extension property lifecycle.
 * <p>
 * The swing-extras 3.0 extension framework invokes {@code loadJarResources()}
 * BEFORE {@code createConfigProperties()}, hands the extension an EMPTY
 * configProperties list, and then REPLACES configProperties wholesale with the
 * return value of {@code createConfigProperties()}. Mutating configProperties
 * inside {@code loadJarResources()} is therefore a silent no-op (and the
 * framework explicitly warns against it: "Don't try to access configProperties
 * from the loadJarResources() method!").
 * <p>
 * The tour guide chooser and the preferred-tags list must therefore be built as
 * real properties in {@code createConfigProperties()}. If they are ever downgraded
 * back to LabelProperty placeholders, the properties dialog presents no chooser
 * and no tag filter, and the visualizer's reloadUI() bails out on its type check,
 * leaving a null tag list that crashes SceneryLoadWorker.requestLoad().
 */
class SceneryExtensionTest {

    private static AbstractProperty findProperty(List<AbstractProperty> properties, String fullyQualifiedName) {
        return properties.stream()
                         .filter(p -> p.getFullyQualifiedName().equals(fullyQualifiedName))
                         .findFirst()
                         .orElse(null);
    }

    @Test
    void createConfigProperties_afterLoadJarResources_shouldExposeRealChooserAndTagListProperties() {
        // GIVEN a fresh extension instance, initialized in the exact order the
        // framework uses (loadJarResources() first, createConfigProperties() second):
        SceneryExtension extension = new SceneryExtension();
        extension.loadJarResources();

        // WHEN we build the config properties:
        List<AbstractProperty> props = extension.createConfigProperties();

        // THEN the tour guide property must be a real CompanionChooserProperty
        // (never a LabelProperty placeholder), so the dialog can present the guides:
        AbstractProperty chooserProp = findProperty(props, SceneryExtension.PROP_COMPANION);
        assertNotNull(chooserProp);
        assertInstanceOf(CompanionChooserProperty.class, chooserProp);

        // AND the preferred tags property must be a real ListProperty, so the
        // dialog can present the scenery tag filter:
        AbstractProperty tagsProp = findProperty(props, SceneryExtension.PROP_SCENERY_TAGS);
        assertNotNull(tagsProp);
        assertInstanceOf(ListProperty.class, tagsProp);
        assertInstanceOf(LabelProperty.class, findProperty(props, SceneryExtension.PROP_INTRO_LABEL));
    }
}