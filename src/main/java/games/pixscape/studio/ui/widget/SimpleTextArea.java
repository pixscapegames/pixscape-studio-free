package games.pixscape.studio.ui.widget;

import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.Input;
import com.badlogic.gdx.scenes.scene2d.InputEvent;
import com.badlogic.gdx.scenes.scene2d.InputListener;
import com.kotcrab.vis.ui.widget.VisTextArea;
import com.kotcrab.vis.ui.widget.VisTextField;

import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Simple TextArea (non-ECS) with reader/applier binding and configurable ENTER handling.
 */
public final class SimpleTextArea extends VisTextArea implements TextInputWidget {

    private Supplier<String> reader;
    private Consumer<String> applier;

    private String lastSyncedValue = "";
    private boolean internalUpdate = false;
    private boolean multilineEditing;

    private VisTextField.TextFieldFilter activeFilter;

    public SimpleTextArea() {
        super("");
        addListener(new InputListener() {
            @Override
            public boolean keyDown(InputEvent event, int keycode) {
                if (keycode == Input.Keys.ENTER || keycode == Input.Keys.NUMPAD_ENTER) {
                    if (applier == null) return false;
                    if (multilineEditing && !controlPressed()) return false;
                    commit();
                    if (getStage() != null) getStage().setKeyboardFocus(null);
                    return true;
                }
                return false;
            }
        });
    }

    /**
     * Plain ENTER inserts a newline; CTRL+ENTER retains the established explicit commit shortcut.
     */
    public SimpleTextArea withMultilineEditing() {
        multilineEditing = true;
        return this;
    }

    public void setTextFieldFilter(VisTextField.TextFieldFilter filter) {
        this.activeFilter = filter;
        super.setTextFieldFilter(filter);
    }

    public SimpleTextArea bind(Supplier<String> reader, Consumer<String> applier) {
        this.reader = reader;
        this.applier = applier;
        refresh();
        return this;
    }

    public void refresh() {
        String value = readCurrentValue();
        if (value == null) value = lastSyncedValue != null ? lastSyncedValue : "";
        lastSyncedValue = value;
        setProgrammaticText(value);
    }

    public boolean acceptForPreview(boolean allowEdit) {
        String value = currentText();
        if (Objects.equals(value, readCurrentValueOrLastSynced())) {
            return true;
        }
        if (!allowEdit || applier == null) {
            return false;
        }
        commit();
        if (!Objects.equals(value, readCurrentValueOrLastSynced())) {
            setProgrammaticText(value);
            return false;
        }
        return true;
    }

    public void commit() {
        if (internalUpdate) return;

        String value = currentText();

        if (applier == null) {
            rollback();
            return;
        }

        String before = readCurrentValueOrLastSynced();
        if (Objects.equals(before, value)) {
            syncFromSourceOr(value);
            return;
        }

        applier.accept(value);
        syncFromSourceOr(value);
    }

    public void rollback() {
        String value = readCurrentValueOrLastSynced();
        setProgrammaticText(value == null ? "" : value);
    }

    private void syncFromSourceOr(String fallbackValue) {
        String current = readCurrentValue();
        if (current != null) {
            lastSyncedValue = current;
            setProgrammaticText(current);
            return;
        }

        lastSyncedValue = fallbackValue != null ? fallbackValue : "";
        setProgrammaticText(lastSyncedValue);
    }

    private String readCurrentValue() {
        return reader != null ? reader.get() : null;
    }

    private String readCurrentValueOrLastSynced() {
        String current = readCurrentValue();
        return current != null ? current : lastSyncedValue;
    }

    private String currentText() {
        String value = getText();
        return value != null ? value : "";
    }

    private void setProgrammaticText(String value) {
        internalUpdate = true;
        try {
            setTextSafely(value == null ? "" : value);
            setCursorPosition(getText().length());
        } finally {
            internalUpdate = false;
        }
    }

    private void setTextSafely(String value) {
        VisTextField.TextFieldFilter filterToRestore = activeFilter;
        super.setTextFieldFilter(null);
        try {
            setText(value);
        } finally {
            super.setTextFieldFilter(filterToRestore);
        }
    }

    private static boolean controlPressed() {
        return Gdx.input != null && (Gdx.input.isKeyPressed(Input.Keys.CONTROL_LEFT)
                || Gdx.input.isKeyPressed(Input.Keys.CONTROL_RIGHT));
    }
}
