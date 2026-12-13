package dev.emotecraftmusic;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.EditBox;
import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;

import java.util.Map;
import java.util.WeakHashMap;

/** Owns window lifecycle, backdrop and presentation for every in-game studio surface. */
public abstract class StudioWindow extends Screen {
    private final StudioTooltip studioTooltip = new StudioTooltip();
    private final Map<AbstractWidget, Component> widgetHints = new WeakHashMap<>();
    private final Map<EditBox, Integer> fieldInsets = new WeakHashMap<>();
    private StudioTooltip.Anchor regionHint;
    private boolean widgetHintsObscured;
    private StudioBackdrop.Region backdrop;
    private float frameVisibility = 1;
    private long opened = System.nanoTime();
    private long closing;
    private Runnable dismiss;
    private float closingFrom;

    protected StudioWindow(Component title) { super(title); }

    @Override public void added() {
        opened = System.nanoTime();
        closing = 0;
        dismiss = null;
    }

    @Override public final boolean isPauseScreen() { return false; }

    @Override public final void extractBackground(GuiGraphicsExtractor g, int mx, int my, float delta) {
        frameVisibility = visibility();
        extractBaseBackground(g, delta);
        backdrop = sidebarRegion((1 - frameVisibility) * 12, frameVisibility);
        if (backdrop != null && backdrop.alpha() > 0) extractBlurredBackground(g);
    }

    protected void extractBaseBackground(GuiGraphicsExtractor g, float delta) {}

    protected StudioBackdrop.Region sidebarRegion(float shift, float alpha) { return null; }

    public final void renderSidebarBackdrop() {
        int blur = minecraft.options.getMenuBackgroundBlurriness();
        if (blur >= 1 && backdrop != null && backdrop.alpha() > 0) {
            var renderer = minecraft.gameRenderer;
            StudioBackdrop.render(renderer.mainRenderTarget(), backdrop,
                    renderer.gameRenderState().windowRenderState.guiScale, blur);
        }
    }

    @Override public final void extractRenderState(GuiGraphicsExtractor g, int mx, int my, float delta) {
        var typography = StudioNanoVG.get();
        var pose = g.pose();
        float visible = frameVisibility;
        float shift = (1 - visible) * 12;
        float opacity = StudioSkin.opacity(visible);
        pose.pushMatrix();
        pose.translate(0, shift);
        typography.begin();
        try {
            int localY = Math.round(my - shift);
            regionHint = null;
            widgetHintsObscured = false;
            extractWindow(g, mx, localY, delta);
            extractTooltip(g, mx, localY);
        } finally {
            typography.end();
            pose.popMatrix();
            StudioSkin.opacity(opacity);
        }
    }

    protected final void tooltip(AbstractWidget widget, Component label) {
        if (label == null) widgetHints.remove(widget);
        else widgetHints.put(widget, label);
    }

    protected final void offerTooltip(Component label, int x, int y, int w, int h, int mx, int my) {
        if (mx >= x && mx < x + w && my >= y && my < y + h) {
            offerTooltip(new StudioTooltip.Anchor(null, label, x, y, w, h, false, false));
        }
    }

    protected final void offerTooltip(StudioTooltip.Anchor anchor) { regionHint = anchor; }

    protected final void obscureWidgetTooltips() { widgetHintsObscured = true; }

    private void extractTooltip(GuiGraphicsExtractor g, int mx, int my) {
        StudioTooltip.Anchor hovered = null;
        StudioTooltip.Anchor focused = null;
        if (regionHint == null && !widgetHintsObscured && !widgetHints.isEmpty()) {
            boolean keyboard = minecraft.getLastInputType().isKeyboard();
            for (var child : children()) {
                if (!(child instanceof AbstractWidget widget) || !widget.visible || !widget.active) continue;
                Component label = widgetHints.get(widget);
                if (label == null) continue;
                if (widget.isMouseOver(mx, my)) hovered = StudioTooltip.Anchor.of(widget, label, false);
                if (keyboard && widget.isFocused()) focused = StudioTooltip.Anchor.of(widget, label, true);
            }
        }
        studioTooltip.extract(g, regionHint != null ? regionHint : focused != null ? focused : hovered);
    }

    protected abstract void extractWindow(GuiGraphicsExtractor g, int mx, int my, float delta);

    protected final void extractControls(GuiGraphicsExtractor g, int mx, int my, float delta) {
        super.extractRenderState(g, mx, my, delta);
    }

    protected final void dismiss(Runnable action) {
        if (dismiss != null) return;
        if (StudioMotion.reduced()) {
            action.run();
            return;
        }
        closingFrom = visibility();
        closing = System.nanoTime();
        dismiss = action;
    }

    @Override public final void tick() {
        if (dismiss != null) {
            if (StudioMotion.reduced() || StudioMotion.elapsed(closing, StudioMotion.CLOSE) >= 1) {
                Runnable action = dismiss;
                dismiss = null;
                action.run();
            }
            return;
        }
        tickWindow();
    }

    protected void tickWindow() {}

    @Override public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
        return dismiss != null || clickWindow(local(event), doubleClick);
    }

    // Borderless EditBoxes only occupy the text area, not the surrounding painted control.
    protected final void fieldPadding(EditBox field, int inset) { fieldInsets.put(field, inset); }

    protected boolean clickWindow(MouseButtonEvent event, boolean doubleClick) {
        if (event.button() == InputConstants.MOUSE_BUTTON_LEFT && !fieldInsets.isEmpty()) {
            for (var child : children()) {
                if (!(child instanceof EditBox field) || !field.active || !field.visible) continue;
                Integer inset = fieldInsets.get(field);
                if (inset == null) continue;
                int top = field.getY() + StudioInputFont.CENTER_OFFSET - StudioLayout.CONTROL_HEIGHT / 2;
                if (event.x() < field.getX() - inset || event.x() >= field.getRight() + inset
                        || event.y() < top || event.y() >= top + StudioLayout.CONTROL_HEIGHT) continue;
                event = new MouseButtonEvent(Math.clamp(event.x(), field.getX(), field.getRight() - 1),
                        Math.clamp(event.y(), field.getY(), field.getBottom() - 1), event.buttonInfo());
                break;
            }
        }
        return super.mouseClicked(event, doubleClick);
    }

    @Override public boolean mouseReleased(MouseButtonEvent event) {
        return dismiss != null || super.mouseReleased(local(event));
    }

    @Override public boolean mouseDragged(MouseButtonEvent event, double dx, double dy) {
        return dismiss != null || super.mouseDragged(local(event), dx, dy);
    }

    @Override public final boolean mouseScrolled(double mx, double my, double sx, double sy) {
        return dismiss != null || scrollWindow(mx, my - (1 - visibility()) * 12, sx, sy);
    }

    protected boolean scrollWindow(double mx, double my, double sx, double sy) {
        return super.mouseScrolled(mx, my, sx, sy);
    }

    @Override public final boolean keyPressed(KeyEvent event) {
        return dismiss != null || handleKey(event);
    }

    protected boolean handleKey(KeyEvent event) {
        if (event.isEscape() && getFocused() instanceof EditBox) {
            setFocused(null);
            return true;
        }
        return super.keyPressed(event);
    }

    private MouseButtonEvent local(MouseButtonEvent event) {
        double shift = (1 - visibility()) * 12;
        return shift == 0 ? event : new MouseButtonEvent(event.x(), event.y() - shift, event.buttonInfo());
    }

    private float visibility() {
        if (StudioMotion.reduced()) return 1;
        if (closing != 0) {
            float t = StudioMotion.elapsed(closing, StudioMotion.CLOSE);
            return closingFrom * (1 - t * t);
        }
        return StudioMotion.ease(StudioMotion.elapsed(opened, StudioMotion.OPEN));
    }
}
