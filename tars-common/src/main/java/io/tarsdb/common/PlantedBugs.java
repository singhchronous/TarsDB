package io.tarsdb.common;

import java.util.EnumSet;
import java.util.List;

/**
 * Which planted bugs (design 13.5) are switched on. Immutable; {@link #none()} in production.
 *
 * <p>The switches are passed to each component through its constructor rather than read from a global
 * flag, so two simulations running side by side can test different bugs without affecting each other.
 */
public final class PlantedBugs {

    private static final PlantedBugs NONE = new PlantedBugs(EnumSet.noneOf(PlantedBug.class));

    private final EnumSet<PlantedBug> enabled;

    private PlantedBugs(EnumSet<PlantedBug> enabled) {
        this.enabled = enabled;
    }

    /** No planted bug is active: the correct system. */
    public static PlantedBugs none() {
        return NONE;
    }

    /** Exactly the given bugs are active. */
    public static PlantedBugs of(PlantedBug... bugs) {
        EnumSet<PlantedBug> set = EnumSet.noneOf(PlantedBug.class);
        set.addAll(List.of(bugs));
        return new PlantedBugs(set);
    }

    /** True if {@code bug} is switched on. */
    public boolean isOn(PlantedBug bug) {
        return enabled.contains(bug);
    }

    /** The bugs switched on, comma-separated, such as "B6,B8"; empty if none. */
    public String names() {
        StringBuilder out = new StringBuilder();
        for (PlantedBug bug : enabled) {
            out.append(out.isEmpty() ? "" : ",").append(bug.name());
        }
        return out.toString();
    }

    @Override
    public String toString() {
        return "PlantedBugs" + enabled; // EnumSet prints in declaration order, so this is stable
    }
}
