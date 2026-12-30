package games.pixscape.studio.service.tiled;

/** A Tiled catalog command would affect a deleted, changed or still referenced resource. */
public final class TileCatalogEditRejectedException extends IllegalStateException {
    public TileCatalogEditRejectedException(String message) {
        super(message);
    }

    public TileCatalogEditRejectedException(String message, Throwable cause) {
        super(message, cause);
    }
}
