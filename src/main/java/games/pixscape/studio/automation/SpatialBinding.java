package games.pixscape.studio.automation;

import games.pixscape.studio.service.property.SpatialActorProperties;

/** One session's last observed coordinate system for a particular opaque entity reference. */
record SpatialBinding(String token, SpatialActorProperties source, int layerStable) {
    boolean matches(SpatialActorProperties current, int layer) {
        return layerStable == layer && source.equals(current);
    }
}
