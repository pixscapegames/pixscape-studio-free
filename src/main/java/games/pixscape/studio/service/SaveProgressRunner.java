package games.pixscape.studio.service;

import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.scenes.scene2d.Stage;
import com.badlogic.gdx.utils.Array;
import games.pixscape.studio.ui.main.SaveProgressDialog;

import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

public final class SaveProgressRunner {

    @FunctionalInterface
    public interface ProgressHandle {
        void update(float progress, String message);
    }

    @FunctionalInterface
    public interface StepAction {
        void run(ProgressHandle progress,
                 Runnable next,
                 Consumer<Throwable> fail);
    }

    public record Step(float progress, String message, StepAction action) {
        public static Step sync(float progress, String message, Runnable action) {
            return new Step(progress, message, (ignoredProgress, next, ignoredFail) -> {
                action.run();
                next.run();
            });
        }

        public static Step async(float progress, String message, StepAction action) {
            return new Step(progress, message, action);
        }
    }

    private final Thread uiThread = Thread.currentThread();
    private final Stage uiStage;
    private final SaveProgressDialog dialog;
    private final String initialMessage;
    private boolean finished;
    private java.util.function.Consumer<Runnable> schedule = action -> Gdx.app.postRunnable(action);
    private float completedProgress;
    private boolean monotone;
    private boolean saving;

    public SaveProgressRunner(Stage uiStage) {
        this(uiStage, new SaveProgressDialog(), "Preparing save...");
        saving = true;
    }

    public SaveProgressRunner(Stage uiStage, String dialogTitle, String initialMessage) {
        this(uiStage, new SaveProgressDialog(dialogTitle, initialMessage), initialMessage);
        dialog.preventUserClose();
    }

    public SaveProgressRunner(Stage uiStage, String title, String message,
                              java.util.function.Consumer<Runnable> afterFrame) {
        this(uiStage, title, message);
        this.schedule = afterFrame;
        this.monotone = true;
    }

    public void cancel() {
        finished = true;
        dialog.remove();
    }

    private void reportProgress(float value, String message) {
        if (saving && Thread.currentThread() == uiThread) {
            updateProgress(value, message);
        } else {
            Gdx.app.postRunnable(() -> updateProgress(value, message));
        }
    }

    private void updateProgress(float value, String message) {
        if (finished) {
            return;
        }
        if ((saving || monotone) && Float.isFinite(value)) {
            completedProgress = Math.max(completedProgress, Math.min(1f, value));
            value = completedProgress;
        }
        dialog.updateProgress(value, message);
    }

    private SaveProgressRunner(Stage uiStage, SaveProgressDialog dialog, String initialMessage) {
        this.uiStage = uiStage;
        this.dialog = dialog;
        this.initialMessage = initialMessage;
    }

    public void run(Array<Step> steps, Runnable onSuccess, java.util.function.Consumer<Throwable> onError) {
        run(steps, onSuccess, onError, () -> false);
    }

    public void run(Array<Step> steps,
                    Runnable onSuccess,
                    java.util.function.Consumer<Throwable> onError,
                    BooleanSupplier finishAfterCurrentStep) {
        finished = false;
        completedProgress = 0f;
        if (steps == null || steps.size == 0) {
            finished = true;
            if (onSuccess != null) {
                onSuccess.run();
            }
            return;
        }

        dialog.updateProgress(0f, initialMessage);
        dialog.show(uiStage);

        schedule.accept(() -> runStep(
                steps, 0, onSuccess, onError, finishAfterCurrentStep
        ));
    }

    private void runStep(Array<Step> steps,
                         int index,
                         Runnable onSuccess,
                         java.util.function.Consumer<Throwable> onError,
                         BooleanSupplier finishAfterCurrentStep) {

        if (finished) return;

        if (index >= steps.size) {
            finishSuccessfully(onSuccess);
            return;
        }

        Step step = steps.get(index);
        updateProgress(step.progress(), step.message());

        // leave one frame for the UI to show the step before launching the action
        schedule.accept(() -> {
            if (finished) {
                return;
            }
            try {
                step.action().run(this::reportProgress, () ->
                                schedule.accept(() -> {
                                    if (finished) {
                                        return;
                                    }
                                    if (finishAfterCurrentStep.getAsBoolean()) {
                                        finishSuccessfully(onSuccess);
                                    } else {
                                        runStep(steps, index + 1, onSuccess, onError, finishAfterCurrentStep);
                                    }
                                }),
                        failure -> Gdx.app.postRunnable(() -> finishWithError(failure, onError)));
            } catch (Throwable t) {
                finishWithError(t, onError);
            }
        });
    }

    private void finishSuccessfully(Runnable onSuccess) {
        if (finished) return;
        finished = true;
        if (monotone) {
            dialog.remove();
        } else {
            dialog.hide();
        }
        if (onSuccess != null) {
            onSuccess.run();
        }
    }

    private void finishWithError(Throwable failure,
                                 java.util.function.Consumer<Throwable> onError) {
        if (finished) return;
        finished = true;
        if (monotone) {
            dialog.remove();
        } else {
            dialog.hide();
        }
        if (onError != null) {
            onError.accept(failure);
        }
    }
}
