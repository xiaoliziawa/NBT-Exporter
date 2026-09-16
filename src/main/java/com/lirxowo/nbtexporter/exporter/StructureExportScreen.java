package com.lirxowo.nbtexporter.exporter;

import com.lirxowo.nbtexporter.NBTExporter;
import com.lirxowo.nbtexporter.exporter.core.StructureScene;
import com.lirxowo.nbtexporter.exporter.render.StructureRenderer;
import com.mojang.blaze3d.platform.InputConstants;
import com.lirxowo.nbtexporter.NBTLang;
import net.minecraft.client.Minecraft;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Checkbox;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;

import javax.annotation.Nonnull;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import java.util.stream.Stream;

public class StructureExportScreen extends Screen {
    private EditBox pathInput;
    private EditBox resolutionInput;
    private EditBox rotXInput;
    private EditBox rotYInput;
    private StructureScene scene;
    private StructureRenderer renderer;
    private final Minecraft minecraft = Minecraft.getInstance();

    private float rotationX = -30f;
    private float rotationY = 45f;
    private float zoom = 1.0f;
    private float panX = 0f;
    private float panY = 0f;
    private boolean dragging = false;
    private boolean angleLocked = false;
    private Checkbox saveConfigCheckbox;

    private static final int SELECTED_RESOLUTION = 2048;
    private static final float SHIFT_SPEED_MULTIPLIER = 3.0f;
    private static final Pattern DIGITS_PATTERN = Pattern.compile("\\d*");
    private static final Pattern ANGLE_PATTERN = Pattern.compile("-?\\d*\\.?\\d*");
    private boolean pendingExport = false;
    private final String initialPath;

    private final List<String> TAB_COMPLETION_LIST = new ArrayList<>();
    private int tabCompletionIndex = -1;
    private String lastInputForSuggestions = null;
    private boolean showSuggestions = false;
    private static final int SUGGESTION_HEIGHT = 12;
    private static final int MAX_SUGGESTIONS = 8;

    public StructureExportScreen(String path) {
        super(NBTLang.translateDirect("screen.structure_export"));
        this.initialPath = path;
    }

    public StructureExportScreen() {
        this(null);
    }

    @Override
    protected void init() {
        ExportConfig cfg = ExportConfig.load();
        rotationX = cfg.rotationX;
        rotationY = cfg.rotationY;
        angleLocked = cfg.angleLocked;
        zoom = cfg.zoom;

        int centerX = this.width / 2;

        pathInput = new EditBox(this.font, centerX - 140, 10, 200, 20, Component.literal("Path"));
        pathInput.setMaxLength(512);
        pathInput.setHint(Component.literal("filename.nbt"));
        pathInput.setResponder(_ -> refreshSuggestions());
        if (initialPath != null) {
            pathInput.setValue(initialPath);
        }
        addRenderableWidget(pathInput);

        addRenderableWidget(Button.builder(NBTLang.translateDirect("export.load"), _ -> loadStructure()).bounds(centerX + 65, 10, 50, 20).build());

        resolutionInput = new EditBox(this.font, centerX - 140, this.height - 30, 130, 20, Component.literal("Resolution"));
        resolutionInput.setMaxLength(5);
        resolutionInput.setValue(String.valueOf(SELECTED_RESOLUTION));
        resolutionInput.setHint(Component.literal("2048"));
        installFilter(resolutionInput, DIGITS_PATTERN, _ -> {});
        addRenderableWidget(resolutionInput);

        addRenderableWidget(Button.builder(NBTLang.translateDirect("export.save"), _ -> pendingExport = true).bounds(centerX + 5, this.height - 30, 110, 20).build());

        int angleY = this.height - 55;
        rotXInput = new EditBox(this.font, centerX - 125, angleY, 45, 20, Component.literal("RotX"));
        rotXInput.setMaxLength(7);
        rotXInput.setValue(String.format("%.1f", rotationX));
        installFilter(rotXInput, ANGLE_PATTERN, text -> {
            try {
                rotationX = Math.clamp(Float.parseFloat(text), -90f, 90f);
            } catch (NumberFormatException ignored) {
            }
        });
        addRenderableWidget(rotXInput);

        rotYInput = new EditBox(this.font, centerX - 50, angleY, 45, 20, Component.literal("RotY"));
        rotYInput.setMaxLength(7);
        rotYInput.setValue(String.format("%.1f", rotationY));
        installFilter(rotYInput, ANGLE_PATTERN, text -> {
            try {
                rotationY = Float.parseFloat(text);
            } catch (NumberFormatException ignored) {
            }
        });
        addRenderableWidget(rotYInput);

        Button lockButton = Button.builder(angleLocked ? NBTLang.translateDirect("export.unlock") : NBTLang.translateDirect("export.lock"), button -> {
            angleLocked = !angleLocked;
            button.setMessage(angleLocked ? NBTLang.translateDirect("export.unlock") : NBTLang.translateDirect("export.lock"));
        }).bounds(centerX + 5, angleY, 40, 20).build();
        addRenderableWidget(lockButton);

        addRenderableWidget(Button.builder(NBTLang.translateDirect("export.rotate"), _ -> {
            rotationY += 90f;
            if (rotationY >= 360f) rotationY -= 360f;
            syncAngleInputs();
        }).bounds(centerX + 48, angleY, 55, 20).build());

        addRenderableWidget(Button.builder(NBTLang.translateDirect("export.reset_angle"), _ -> {
            ExportConfig preset = ExportConfig.load();
            rotationX = preset.rotationX;
            rotationY = preset.rotationY;
            zoom = preset.zoom;
            syncAngleInputs();
        }).bounds(centerX + 106, angleY, 40, 20).build());

        saveConfigCheckbox = Checkbox.builder(NBTLang.translateDirect("export.save_config"), this.font).pos(centerX + 149, angleY).selected(false).build();
        addRenderableWidget(saveConfigCheckbox);

        if (initialPath != null && scene == null) {
            loadStructure();
        }
    }

    private void installFilter(EditBox box, Pattern pattern, Consumer<String> onValidInput) {
        String[] lastAccepted = {box.getValue()};
        boolean[] reverting = {false};
        box.setResponder(text -> {
            if (reverting[0]) {
                return;
            }
            if (!pattern.matcher(text).matches()) {
                reverting[0] = true;
                box.setValue(lastAccepted[0]);
                reverting[0] = false;
                return;
            }
            lastAccepted[0] = text;
            onValidInput.accept(text);
        });
    }

    private void syncAngleInputs() {
        if (rotXInput != null && !rotXInput.isFocused()) {
            rotXInput.setValue(String.format("%.1f", rotationX));
        }
        if (rotYInput != null && !rotYInput.isFocused()) {
            rotYInput.setValue(String.format("%.1f", rotationY));
        }
    }

    private void loadStructure() {
        String pathStr = pathInput.getValue().trim();

        if (pathStr.isEmpty()) {
            return;
        }

        if (!pathStr.endsWith(".nbt")) {
            pathStr = pathStr + ".nbt";
        }

        Path path = minecraft.gameDirectory.toPath().resolve("schematics").resolve(pathStr);

        if (!Files.exists(path)) {
            if (minecraft.player != null) {
                minecraft.player.sendSystemMessage(Component.literal("File not found: " + pathStr));
            }
            return;
        }

        try {
            scene = StructureScene.loadFromFile(path);

            if (!scene.getMissingBlocks().isEmpty() && minecraft.player != null) {
                minecraft.player.sendSystemMessage(Component.literal("§e[Warning] Missing blocks: " + String.join(", ", scene.getMissingBlocks())));
            }

            if (minecraft.level != null) {
                if (renderer != null) {
                    renderer.close();
                }
                renderer = new StructureRenderer(scene, minecraft.level);
            }
        } catch (IOException exception) {
            NBTExporter.LOGGER.error("Failed to load structure: {}", pathStr, exception);
            if (minecraft.player != null) {
                minecraft.player.sendSystemMessage(Component.literal("Failed to load: " + exception.getMessage()));
            }
        }
    }

    private void refreshSuggestions() {
        String input = pathInput.getValue().trim().toLowerCase();

        if (input.equals(lastInputForSuggestions)) {
            return;
        }

        lastInputForSuggestions = input;
        TAB_COMPLETION_LIST.clear();
        tabCompletionIndex = -1;

        Path schematicsDir = minecraft.gameDirectory.toPath().resolve("schematics");

        if (Files.isDirectory(schematicsDir)) {
            try (Stream<Path> stream = Files.list(schematicsDir)) {
                stream.filter(path -> path.toString().endsWith(".nbt")).map(path -> path.getFileName().toString()).filter(name -> name.toLowerCase().startsWith(input)).sorted().forEach(TAB_COMPLETION_LIST::add);
            } catch (Exception ignored) {
            }
        }

        showSuggestions = pathInput.isFocused() && !TAB_COMPLETION_LIST.isEmpty();
    }

    @Override
    public void extractRenderState(@Nonnull GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
        if (!pathInput.isFocused() && !resolutionInput.isFocused() && !rotXInput.isFocused() && !rotYInput.isFocused()) {
            DeltaTracker deltaTracker = minecraft.getDeltaTracker();
            float frameTicks = Math.max(deltaTracker.getRealtimeDeltaTicks(), 0.05f);
            float panSpeed = 0.02f * frameTicks / Math.max(zoom, 0.1f);
            if (isShiftDown()) {
                panSpeed *= SHIFT_SPEED_MULTIPLIER;
            }

            if (InputConstants.isKeyDown(InputConstants.KEY_A)) {
                panX += panSpeed;
            }
            if (InputConstants.isKeyDown(InputConstants.KEY_D)) {
                panX -= panSpeed;
            }
            if (InputConstants.isKeyDown(InputConstants.KEY_W)) {
                panY -= panSpeed;
            }
            if (InputConstants.isKeyDown(InputConstants.KEY_S)) {
                panY += panSpeed;
            }
        }
        if (scene != null && renderer != null) {
            renderer.renderPreview(graphics, 0, 0, this.width, this.height, rotationX, rotationY, zoom, panX, panY);
        }

        super.extractRenderState(graphics, mouseX, mouseY, partialTick);

        int angleY = this.height - 50;
        int centerLabelX = this.width / 2;
        graphics.text(this.font, "X:", centerLabelX - 140, angleY, 0xFFFFFFFF);
        graphics.text(this.font, "Y:", centerLabelX - 65, angleY, 0xFFFFFFFF);

        if (scene == null || renderer == null) {
            graphics.centeredText(this.font, NBTLang.translateDirect("export.no_structure"), this.width / 2, this.height / 2, 0xFFAAAAAA);
        } else if (renderer.buildProgress() < 1f) {
            int percent = Math.round(renderer.buildProgress() * 100f);
            graphics.centeredText(this.font, NBTLang.translateDirect("export.building", percent), this.width / 2, this.height / 2, 0xFFFFFFFF);
        }
        if (pendingExport && renderer != null) {
            pendingExport = false;
            doExport();
        }
        if (pathInput.isFocused()) {
            refreshSuggestions();
        }
        showSuggestions = pathInput.isFocused() && !TAB_COMPLETION_LIST.isEmpty();
        if (showSuggestions) {
            int dropX = pathInput.getX();
            int dropY = pathInput.getY() + pathInput.getHeight();
            int dropW = pathInput.getWidth();
            int visibleCount = Math.min(TAB_COMPLETION_LIST.size(), MAX_SUGGESTIONS);
            graphics.fill(dropX, dropY, dropX + dropW, dropY + visibleCount * SUGGESTION_HEIGHT, 0xE0000000);
            graphics.fill(dropX, dropY, dropX + 1, dropY + visibleCount * SUGGESTION_HEIGHT, 0xFF555555);
            graphics.fill(dropX + dropW - 1, dropY, dropX + dropW, dropY + visibleCount * SUGGESTION_HEIGHT, 0xFF555555);
            graphics.fill(dropX, dropY + visibleCount * SUGGESTION_HEIGHT - 1, dropX + dropW, dropY + visibleCount * SUGGESTION_HEIGHT, 0xFF555555);
            for (int i = 0; i < visibleCount; i++) {
                int itemY = dropY + i * SUGGESTION_HEIGHT;
                boolean hovered = mouseX >= dropX && mouseX < dropX + dropW && mouseY >= itemY && mouseY < itemY + SUGGESTION_HEIGHT;
                boolean selected = i == tabCompletionIndex;
                if (selected || hovered) {
                    graphics.fill(dropX + 1, itemY, dropX + dropW - 1, itemY + SUGGESTION_HEIGHT, 0xFF333355);
                }
                int textColor = selected ? 0xFFFFFF00 : (hovered ? 0xFFFFFFCC : 0xFFCCCCCC);
                graphics.text(this.font, TAB_COMPLETION_LIST.get(i), dropX + 3, itemY + 2, textColor);
            }
        }
    }

    private static boolean isShiftDown() {
        return InputConstants.isKeyDown(InputConstants.KEY_LSHIFT) || InputConstants.isKeyDown(InputConstants.KEY_RSHIFT);
    }

    private void doExport() {
        int resolution;

        try {
            resolution = Integer.parseInt(resolutionInput.getValue().trim());
        } catch (NumberFormatException exception) {
            resolution = SELECTED_RESOLUTION;
        }

        resolution = Math.clamp(resolution, 1024, 16384);

        String pathStr = pathInput.getValue().trim();

        String baseName = Path.of(pathStr).getFileName().toString().replaceAll("\\.[^.]+$", "");

        Path exportDir = minecraft.gameDirectory.toPath().resolve("screenshots").resolve("exports");

        Path outputPath = exportDir.resolve(baseName + "_" + resolution + ".png");

        if (minecraft.player != null) {
            minecraft.player.sendSystemMessage(Component.literal("§7Exporting..."));
        }

        renderer.exportToPng(outputPath, resolution, rotationX, rotationY, zoom, panX, panY, path -> {
            if (minecraft.player != null) {
                minecraft.player.sendSystemMessage(NBTLang.translateDirect("export.success", path.toString()));
            }
        }, error -> {
            if (minecraft.player != null) {
                minecraft.player.sendSystemMessage(Component.literal("Export failed: " + error.getMessage()));
            }
        });
    }

    @Override
    public boolean keyPressed(@Nonnull KeyEvent event) {
        int keyCode = event.key();
        if (pathInput.isFocused() && showSuggestions && !TAB_COMPLETION_LIST.isEmpty()) {
            int visibleCount = Math.min(TAB_COMPLETION_LIST.size(), MAX_SUGGESTIONS);
            if (keyCode == InputConstants.KEY_DOWN) {
                tabCompletionIndex = Math.min(tabCompletionIndex + 1, visibleCount - 1);
                return true;
            }
            if (keyCode == InputConstants.KEY_UP) {
                tabCompletionIndex = Math.max(tabCompletionIndex - 1, 0);
                return true;
            }
            if ((keyCode == InputConstants.KEY_TAB || keyCode == InputConstants.KEY_RETURN) && tabCompletionIndex >= 0) {
                applySuggestion(tabCompletionIndex);
                return true;
            }
            if (keyCode == InputConstants.KEY_TAB) {
                applySuggestion(0);
                return true;
            }
            if (keyCode == InputConstants.KEY_ESCAPE) {
                showSuggestions = false;
                return true;
            }
        }
        return super.keyPressed(event);
    }

    private void applySuggestion(int index) {
        if (index >= 0 && index < TAB_COMPLETION_LIST.size()) {
            pathInput.setValue(TAB_COMPLETION_LIST.get(index));
            showSuggestions = false;
            tabCompletionIndex = -1;
            lastInputForSuggestions = null;
        }
    }

    @Override
    public boolean mouseClicked(@Nonnull MouseButtonEvent event, boolean doubleClick) {
        double mouseX = event.x();
        double mouseY = event.y();
        int button = event.button();

        if (button == InputConstants.MOUSE_BUTTON_LEFT && showSuggestions && !TAB_COMPLETION_LIST.isEmpty()) {
            int dropX = pathInput.getX();
            int dropY = pathInput.getY() + pathInput.getHeight();
            int dropW = pathInput.getWidth();

            int visibleCount = Math.min(TAB_COMPLETION_LIST.size(), MAX_SUGGESTIONS);

            if (mouseX >= dropX && mouseX < dropX + dropW && mouseY >= dropY && mouseY < dropY + visibleCount * SUGGESTION_HEIGHT) {

                int clickedIndex = (int) ((mouseY - dropY) / SUGGESTION_HEIGHT);

                if (clickedIndex >= 0 && clickedIndex < visibleCount) {
                    applySuggestion(clickedIndex);
                    return true;
                }
            }
        }

        if (super.mouseClicked(event, doubleClick)) {
            return true;
        }

        if (button == InputConstants.MOUSE_BUTTON_LEFT && mouseY > 35 && mouseY < this.height - 40) {
            dragging = true;
            return true;
        }

        return false;
    }

    @Override
    public boolean mouseReleased(@Nonnull MouseButtonEvent event) {
        if (event.button() == InputConstants.MOUSE_BUTTON_LEFT) {
            dragging = false;
        }
        return super.mouseReleased(event);
    }

    @Override
    public boolean mouseDragged(@Nonnull MouseButtonEvent event, double dragX, double dragY) {
        if (dragging && event.button() == InputConstants.MOUSE_BUTTON_LEFT && !angleLocked) {
            rotationY += (float) dragX * 0.5f;
            rotationX += (float) dragY * 0.5f;
            rotationX = Math.clamp(rotationX, -90f, 90f);
            syncAngleInputs();
            return true;
        }
        return super.mouseDragged(event, dragX, dragY);
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
        zoom = (float) Math.clamp(zoom + scrollY * 0.1, 0.1, 10.0);
        return true;
    }

    @Override
    public void onClose() {
        if (renderer != null) {
            renderer.close();
        }
        if (saveConfigCheckbox != null && saveConfigCheckbox.selected()) {
            ExportConfig cfg = new ExportConfig();
            cfg.rotationX = rotationX;
            cfg.rotationY = rotationY;
            cfg.angleLocked = angleLocked;
            cfg.zoom = zoom;
            ExportConfig.save(cfg);
        }
        super.onClose();
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }
}
