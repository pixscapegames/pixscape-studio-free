package games.pixscape.studio.ui.main;

import games.pixscape.studio.service.runtimeavailability.SceneHudRuntimeExport;

import java.io.IOException;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

final class PreviewLaunchSupport {

    private static final String DEFAULT_ERROR_MESSAGE = "Preview could not be launched.";

    private PreviewLaunchSupport() {
    }

    static void reportFailure(Exception failure, BiConsumer<String, Throwable> technicalLogger,
                              Consumer<String> popupConsumer) {
        if (failure instanceof RuntimeException bug
                && !(failure instanceof SceneHudRuntimeExport.UnsavedHudException)
                && !(failure instanceof games.pixscape.studio.service.runtimeavailability.SceneHudDependencyCollector.DependencyException)
                && !(failure instanceof IllegalArgumentException)
                && !(failure instanceof com.badlogic.gdx.utils.GdxRuntimeException)
                && !(failure.getCause() instanceof IOException)) {
            throw bug;
        }
        technicalLogger.accept("Preview launch failed", failure);
        popupConsumer.accept(userMessageFor(failure));
    }

    static String userMessageFor(Throwable ex) {
        if (ex == null) return DEFAULT_ERROR_MESSAGE;
        String message = ex.getMessage();
        if (message == null || message.isBlank()) return DEFAULT_ERROR_MESSAGE;
        return message;
    }
}
