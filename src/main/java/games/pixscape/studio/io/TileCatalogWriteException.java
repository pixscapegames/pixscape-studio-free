package games.pixscape.studio.io;

import com.badlogic.gdx.files.FileHandle;

import java.io.IOException;
import java.nio.file.AccessDeniedException;

/** Diagnoses only the save step of a Tiled catalog command, before publication. */
public final class TileCatalogWriteException extends IllegalStateException {
    private TileCatalogWriteException(String message, RuntimeException failure) {
        super(message, failure);
    }

    public static RuntimeException diagnose(FileHandle file, RuntimeException failure) {
        // StudioIO and FileHandle wrap file system exceptions. Keep the original chain.
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof AccessDeniedException || cause instanceof SecurityException) {
                return new TileCatalogWriteException("Access denied while saving " + file.path(), failure);
            }
            if (cause instanceof IOException io) {
                return new TileCatalogWriteException("Could not save " + file.path() + "\n" + io, failure);
            }
        }
        return failure;
    }
}
