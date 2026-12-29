package games.pixscape.studio.service.hud;

import games.pixscape.runtime.hud.document.*;

import java.util.ArrayList;
import java.util.function.UnaryOperator;

/** Isolates editable HUD trees without involving the history or persistence formats. */
final class HudDocumentCopies {
    private HudDocumentCopies() {
    }

    static HudDocumentV1 copy(HudDocumentV1 source) {
        var target = new HudDocumentV1();
        target.schemaVersion = source.schemaVersion;
        target.root = copy(source.root);
        return target;
    }

    private static HudNode copy(HudNode source) {
        if (source == null) {
            return null;
        }
        var target = new HudNode();
        target.id = source.id;
        target.kind = source.kind;
        if (source.actor == null) {
            target.actor = null;
        } else {
            target.actor.width = source.actor.width;
            target.actor.height = source.actor.height;
        }
        target.fillParent = source.fillParent;
        target.visible = source.visible;
        target.tooltip = copy(source.tooltip);
        target.windowActions = copyList(source.windowActions, target.windowActions, HudDocumentCopies::copy);
        target.image = copy(source.image);
        target.label = copy(source.label);
        target.textraLabel = copy(source.textraLabel);
        target.textButton = copy(source.textButton);
        target.imageButton = copy(source.imageButton);
        target.imageTextButton = copy(source.imageTextButton);
        target.textField = copy(source.textField);
        target.selectBox = copy(source.selectBox);
        target.list = copy(source.list);
        target.checkBox = copy(source.checkBox);
        target.slider = copy(source.slider);
        target.progressBar = copy(source.progressBar);
        target.container = copy(source.container);
        target.scrollPane = copy(source.scrollPane);
        target.window = copy(source.window);
        target.dialog = copy(source.dialog);
        target.table = copy(source.table);
        target.children = copyList(source.children, target.children, HudDocumentCopies::copy);
        return target;
    }

    private static HudTooltipData copy(HudTooltipData source) {
        if (source == null) {
            return null;
        }
        var target = new HudTooltipData();
        target.text = source.text;
        target.styleName = source.styleName;
        target.fontAssetId = source.fontAssetId;
        return target;
    }

    private static HudWindowAction copy(HudWindowAction source) {
        if (source == null) {
            return null;
        }
        var target = new HudWindowAction();
        target.targetId = source.targetId;
        target.action = source.action;
        return target;
    }

    private static HudImageData copy(HudImageData source) {
        if (source == null) {
            return null;
        }
        var target = new HudImageData();
        target.source = source.source;
        target.resourceName = source.resourceName;
        return target;
    }

    private static HudLabelData copy(HudLabelData source) {
        if (source == null) {
            return null;
        }
        var target = new HudLabelData();
        target.text = source.text;
        target.styleName = source.styleName;
        target.fontAssetId = source.fontAssetId;
        return target;
    }

    private static HudTextraLabelData copy(HudTextraLabelData source) {
        if (source == null) {
            return null;
        }
        var target = new HudTextraLabelData();
        target.text = source.text;
        target.styleName = source.styleName;
        target.fontAssetId = source.fontAssetId;
        target.typingEnabled = source.typingEnabled;
        return target;
    }

    private static HudTextButtonData copy(HudTextButtonData source) {
        if (source == null) {
            return null;
        }
        var target = new HudTextButtonData();
        target.text = source.text;
        target.styleName = source.styleName;
        target.fontAssetId = source.fontAssetId;
        return target;
    }

    private static HudImageButtonData copy(HudImageButtonData source) {
        if (source == null) {
            return null;
        }
        var target = new HudImageButtonData();
        target.styleName = source.styleName;
        target.imageUp = copy(source.imageUp);
        target.imageDown = copy(source.imageDown);
        target.imageOver = copy(source.imageOver);
        target.imageDisabled = copy(source.imageDisabled);
        target.imageChecked = copy(source.imageChecked);
        target.imageCheckedDown = copy(source.imageCheckedDown);
        target.imageCheckedOver = copy(source.imageCheckedOver);
        return target;
    }

    private static HudImageTextButtonData copy(HudImageTextButtonData source) {
        if (source == null) {
            return null;
        }
        var target = new HudImageTextButtonData();
        target.text = source.text;
        target.styleName = source.styleName;
        target.fontAssetId = source.fontAssetId;
        target.imageUp = copy(source.imageUp);
        target.imageDown = copy(source.imageDown);
        target.imageOver = copy(source.imageOver);
        target.imageDisabled = copy(source.imageDisabled);
        target.imageChecked = copy(source.imageChecked);
        target.imageCheckedDown = copy(source.imageCheckedDown);
        target.imageCheckedOver = copy(source.imageCheckedOver);
        return target;
    }

    private static HudTextFieldData copy(HudTextFieldData source) {
        if (source == null) {
            return null;
        }
        var target = new HudTextFieldData();
        target.text = source.text;
        target.messageText = source.messageText;
        target.styleName = source.styleName;
        target.fontAssetId = source.fontAssetId;
        target.maxLength = source.maxLength;
        target.passwordMode = source.passwordMode;
        return target;
    }

    private static HudSelectBoxData copy(HudSelectBoxData source) {
        if (source == null) {
            return null;
        }
        var target = new HudSelectBoxData();
        target.items = copyList(source.items, target.items, UnaryOperator.identity());
        target.selectedIndex = source.selectedIndex;
        target.styleName = source.styleName;
        target.fontAssetId = source.fontAssetId;
        target.maxListCount = source.maxListCount;
        target.disabled = source.disabled;
        return target;
    }

    private static HudListData copy(HudListData source) {
        if (source == null) {
            return null;
        }
        var target = new HudListData();
        target.items = copyList(source.items, target.items, UnaryOperator.identity());
        target.selectedIndex = source.selectedIndex;
        target.required = source.required;
        target.styleName = source.styleName;
        target.fontAssetId = source.fontAssetId;
        return target;
    }

    private static HudCheckBoxData copy(HudCheckBoxData source) {
        if (source == null) {
            return null;
        }
        var target = new HudCheckBoxData();
        target.text = source.text;
        target.styleName = source.styleName;
        target.fontAssetId = source.fontAssetId;
        target.checked = source.checked;
        target.disabled = source.disabled;
        return target;
    }

    private static HudSliderData copy(HudSliderData source) {
        if (source == null) {
            return null;
        }
        var target = new HudSliderData();
        target.orientation = source.orientation;
        target.min = source.min;
        target.max = source.max;
        target.stepSize = source.stepSize;
        target.value = source.value;
        target.styleName = source.styleName;
        target.disabled = source.disabled;
        return target;
    }

    private static HudProgressBarData copy(HudProgressBarData source) {
        if (source == null) {
            return null;
        }
        var target = new HudProgressBarData();
        target.orientation = source.orientation;
        target.min = source.min;
        target.max = source.max;
        target.stepSize = source.stepSize;
        target.value = source.value;
        target.styleName = source.styleName;
        target.disabled = source.disabled;
        return target;
    }

    private static HudContainerData copy(HudContainerData source) {
        if (source == null) {
            return null;
        }
        var target = new HudContainerData();
        target.clip = source.clip;
        return target;
    }

    private static HudScrollPaneData copy(HudScrollPaneData source) {
        if (source == null) {
            return null;
        }
        var target = new HudScrollPaneData();
        target.styleName = source.styleName;
        target.scrollingDisabledX = source.scrollingDisabledX;
        target.scrollingDisabledY = source.scrollingDisabledY;
        target.fadeScrollBars = source.fadeScrollBars;
        target.flickScroll = source.flickScroll;
        target.smoothScrolling = source.smoothScrolling;
        target.overscrollX = source.overscrollX;
        target.overscrollY = source.overscrollY;
        return target;
    }

    private static HudWindowData copy(HudWindowData source) {
        if (source == null) {
            return null;
        }
        // The window field has no JSON type tag. Only dialog can round-trip resultButtons.
        if (source.getClass() != HudWindowData.class) {
            throw new HudEditRejectedException("HUD window requires a plain window payload.");
        }
        var target = new HudWindowData();
        copyWindowFields(source, target);
        return target;
    }

    private static void copyWindowFields(HudWindowData source, HudWindowData target) {
        target.title = source.title;
        target.styleName = source.styleName;
        target.fontAssetId = source.fontAssetId;
        target.movable = source.movable;
        target.resizable = source.resizable;
        target.modal = source.modal;
        target.keepWithinStage = source.keepWithinStage;
    }

    private static HudDialogData copy(HudDialogData source) {
        if (source == null) {
            return null;
        }
        var target = new HudDialogData();
        copyWindowFields(source, target);
        target.resultButtons = copyList(source.resultButtons, target.resultButtons, HudDocumentCopies::copy);
        return target;
    }

    private static HudDialogResultButton copy(HudDialogResultButton source) {
        if (source == null) {
            return null;
        }
        var target = new HudDialogResultButton();
        target.button = copy(source.button);
        target.resultId = source.resultId;
        target.closeAfterActivation = source.closeAfterActivation;
        return target;
    }

    private static HudTableLayout copy(HudTableLayout source) {
        if (source == null) {
            return null;
        }
        var target = new HudTableLayout();
        target.columns = source.columns;
        target.rows = copyList(source.rows, target.rows, HudDocumentCopies::copy);
        return target;
    }

    private static HudTableRow copy(HudTableRow source) {
        if (source == null) {
            return null;
        }
        var target = new HudTableRow();
        target.cells = copyList(source.cells, target.cells, HudDocumentCopies::copy);
        return target;
    }

    private static HudTableCell copy(HudTableCell source) {
        if (source == null) {
            return null;
        }
        var target = new HudTableCell();
        target.id = source.id;
        target.colspan = source.colspan;
        target.constraints = copy(source.constraints, target.constraints);
        target.content = copy(source.content);
        return target;
    }

    private static HudCellConstraints copy(HudCellConstraints source, HudCellConstraints target) {
        if (source == null) {
            return null;
        }
        if (target == null) {
            target = new HudCellConstraints();
        }
        target.minWidth = source.minWidth;
        target.minHeight = source.minHeight;
        target.prefWidth = source.prefWidth;
        target.prefHeight = source.prefHeight;
        target.maxWidth = source.maxWidth;
        target.maxHeight = source.maxHeight;
        target.padTop = source.padTop;
        target.padRight = source.padRight;
        target.padBottom = source.padBottom;
        target.padLeft = source.padLeft;
        target.fillX = source.fillX;
        target.fillY = source.fillY;
        target.expandX = source.expandX;
        target.expandY = source.expandY;
        target.uniformX = source.uniformX;
        target.uniformY = source.uniformY;
        target.horizontalAlign = source.horizontalAlign;
        target.verticalAlign = source.verticalAlign;
        return target;
    }

    private static HudChild copy(HudChild source) {
        if (source == null) {
            return null;
        }
        var target = new HudChild();
        target.node = copy(source.node);
        target.placementKind = source.placementKind;
        target.cell = copy(source.cell, target.cell);
        target.free = copy(source.free);
        return target;
    }

    private static HudFreePlacement copy(HudFreePlacement source) {
        if (source == null) {
            return null;
        }
        var target = new HudFreePlacement();
        target.horizontalAnchor = source.horizontalAnchor;
        target.verticalAnchor = source.verticalAnchor;
        target.pivotX = source.pivotX;
        target.pivotY = source.pivotY;
        target.offsetX = source.offsetX;
        target.offsetY = source.offsetY;
        return target;
    }

    private static <T> ArrayList<T> copyList(ArrayList<T> source, ArrayList<T> target, UnaryOperator<T> copy) {
        if (source == null) {
            return null;
        }
        target.ensureCapacity(source.size());
        for (T element : source) {
            target.add(copy.apply(element));
        }
        return target;
    }
}
