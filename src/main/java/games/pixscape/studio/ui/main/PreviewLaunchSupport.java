package games.pixscape.studio.ui.main;

import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

final class PreviewLaunchSupport {

    private static final String DEFAULT_ERROR_MESSAGE = "Preview could not be launched.";

    private PreviewLaunchSupport() {
    }

    static boolean launchKeepingEditorAlive(
            boolean dirty,
            Runnable saveAction,
            Runnable launchPreviewAction,
            BiConsumer<String, Throwable> technicalLogger,
            Consumer<String> popupConsumer
    ) {
        Objects.requireNonNull(saveAction, "saveAction");
        Objects.requireNonNull(launchPreviewAction, "launchPreviewAction");
        Objects.requireNonNull(technicalLogger, "technicalLogger");
        Objects.requireNonNull(popupConsumer, "popupConsumer");

        try {
            if (dirty) {
                saveAction.run();
            }
            launchPreviewAction.run();
            return true;
        } catch (RuntimeException ex) {
            reportFailure(ex, technicalLogger, popupConsumer);
            return false;
        }
    }

    static void reportFailure(Exception failure, BiConsumer<String, Throwable> technicalLogger,
                              Consumer<String> popupConsumer) {
        if (failure instanceof IllegalStateException invariant) {
            throw invariant;
        }
        technicalLogger.accept("Preview launch failed", failure);
        popupConsumer.accept(userMessageFor(failure));
    }

    static String saveFailureMessage(Throwable failure) {
        if (failure instanceof Error error) {
            throw error;
        }
        if (failure instanceof games.pixscape.studio.service.SceneService.DeliveryFailure delivery) {
            String prefix = delivery.action == games.pixscape.studio.service.SceneService.PreviewAction.SAVE
                    ? "Project and scene saved. " : "";
            String message = delivery.replacementFailed ? "Runtime export could not be replaced: " : "Runtime export failed: ";
            return prefix + message + userMessageFor(delivery.getCause());
        }
        if (failure instanceof java.util.concurrent.CancellationException) {
            return userMessageFor(failure);
        }
        if (failure instanceof RuntimeException internal
                && !(internal instanceof com.badlogic.gdx.utils.GdxRuntimeException)
                && !(internal instanceof IllegalArgumentException)) {
            throw internal;
        }
        return "Save before preview failed: " + userMessageFor(failure);
    }

    static String userMessageFor(Throwable ex) {
        if (ex == null) return DEFAULT_ERROR_MESSAGE;
        String message = ex.getMessage();
        if (message == null || message.isBlank()) return DEFAULT_ERROR_MESSAGE;
        return message;
    }
}
