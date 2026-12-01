package io.github.mrexz.cistability;

import io.github.mrexz.cistability.config.NotifyTarget;
import io.github.mrexz.cistability.config.ViewConfig;
import java.util.List;

/** Configures the example views (as {@link Section#EXAMPLE}) the way an admin would, through the config. */
final class TestViews {

    private TestViews() {}

    static void example(NotifyTarget... notify) {
        ViewConfig components = new ViewConfig(
                "Components",
                "components/(?<name>cp|cpc|ddb|ddb-model|kafka-gw|mpp-tdp-connectors|nfs-gw|s3-gw|table-gw|ui)-build");
        ViewConfig image = new ViewConfig("Image build", "image-build");
        ViewConfig validation = new ViewConfig("Image validation", "promote-component");
        for (ViewConfig v : List.of(components, image, validation)) {
            v.setNotify(List.of(notify));
        }
        CiStabilityConfiguration.get().setViews(List.of(components, image, validation));
    }
}
