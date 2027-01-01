package mcp;

import arc.*;
import arc.func.*;
import arc.graphics.*;
import arc.scene.ui.*;
import arc.struct.*;
import arc.util.*;
import mindustry.*;
import mindustry.audio.*;
import mindustry.core.*;
import mindustry.entities.units.*;
import mindustry.game.*;
import mindustry.input.*;
import mindustry.mod.Mods;
import mindustry.ui.dialogs.*;
import mindustry.ui.fragments.*;
import sun.misc.Unsafe;

import java.lang.reflect.Field;
import java.util.Collection;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Minimal headless stubs for Vars.ui, Vars.control, and Vars.mods so Mindustry's native
 * NetClient, Net, and Logic can run in headless client mode without OpenGL/Scene2D.
 */
public final class HeadlessStubs {
    private static final Unsafe UNSAFE;
    public static volatile String lastUiMessage = "";
    public static HeadlessMods headlessMods;

    static {
        try {
            Field f = Unsafe.class.getDeclaredField("theUnsafe");
            f.setAccessible(true);
            UNSAFE = (Unsafe) f.get(null);
        } catch (Exception e) {
            throw new RuntimeException("Failed to acquire Unsafe for headless UI stubbing", e);
        }
    }

    @SuppressWarnings("unchecked")
    public static <T> T allocate(Class<T> clazz) {
        try {
            return (T) UNSAFE.allocateInstance(clazz);
        } catch (InstantiationException e) {
            throw new RuntimeException("Failed to allocate stub: " + clazz.getName(), e);
        }
    }

    public static void install(CopyOnWriteArrayList<String> chatLog) {
        Core.camera = new Camera();
        Core.camera.width = 1280f;
        Core.camera.height = 720f;
        Core.bundle = I18NBundle.createEmptyBundle();

        HeadlessUI ui = allocate(HeadlessUI.class);
        ui.loadfrag = new HeadlessLoadingFragment();
        HeadlessChatFragment chat = allocate(HeadlessChatFragment.class);
        chat.chatLog = chatLog;
        ui.chatfrag = chat;
        ui.join = allocate(HeadlessJoinDialog.class);
        ui.restart = allocate(HeadlessGameOverDialog.class);
        Vars.ui = ui;

        Control control = allocate(Control.class);
        HeadlessInputHandler input = allocate(HeadlessInputHandler.class);
        input.isBuilding = true;
        control.input = input;
        control.sound = allocate(HeadlessSoundControl.class);
        Vars.control = control;

        headlessMods = new HeadlessMods();
        Vars.mods = headlessMods;
    }

    public static class HeadlessMods extends Mods {
        private final CopyOnWriteArrayList<String> extraMods = new CopyOnWriteArrayList<>();

        public void setExtraMods(Collection<String> modsList) {
            extraMods.clear();
            if (modsList == null) return;
            for (String m : modsList) {
                if (m != null) {
                    String trimmed = m.trim();
                    if (!trimmed.isEmpty() && !extraMods.contains(trimmed)) {
                        extraMods.add(trimmed);
                    }
                }
            }
        }

        @Override
        public Seq<String> getModStrings() {
            Seq<String> out = super.getModStrings();
            for (String m : extraMods) {
                if (!out.contains(m)) {
                    out.add(m);
                }
            }
            return out;
        }
    }

    public static class HeadlessUI extends UI {
        @Override public void showErrorMessage(String text) {
            lastUiMessage = Strings.stripColors(text == null ? "" : text).trim();
            Log.err("[UI Error] @", text);
        }
        @Override public void showException(Throwable t) {
            lastUiMessage = t == null ? "" : String.valueOf(t);
            Log.err("[UI Exception]", t);
        }
        @Override public void showException(String text, Throwable exc) {
            lastUiMessage = Strings.stripColors((text == null ? "" : text + ": ") + exc).trim();
            Log.err("[UI Exception] " + text, exc);
        }
        @Override public void showText(String titleText, String text) {
            lastUiMessage = Strings.stripColors((titleText == null ? "" : titleText + ": ") + (text == null ? "" : text)).trim();
            Log.info("[UI Text] @: @", titleText, text);
        }
        @Override public void showText(String titleText, String text, int align) {
            lastUiMessage = Strings.stripColors((titleText == null ? "" : titleText + ": ") + (text == null ? "" : text)).trim();
            Log.info("[UI Text] @: @", titleText, text);
        }
        @Override public void showInfoText(String titleText, String text) { Log.info("[UI InfoText] @: @", titleText, text); }
        @Override public void showSmall(String titleText, String text) { Log.info("[UI Small] @: @", titleText, text); }
        @Override public void showInfo(String info) { Log.info("[UI Info] @", info); }
        @Override public void showInfoFade(String info) { Log.info("[UI Fade] @", info); }
        @Override public void showInfoFade(String info, float duration) { Log.info("[UI Fade] @", info); }
        @Override public void showInfoToast(String info, float duration) { Log.info("[UI Toast] @", info); }
    }

    public static class HeadlessLoadingFragment extends LoadingFragment {
        @Override public void show() {}
        @Override public void show(String text) { Log.info("[Load] @", text); }
        @Override public void hide() {}
        @Override public boolean shown() { return false; }
        @Override public void setButton(Runnable listener) {}
        @Override public void showProgressBar() {}
        @Override public boolean showingProgress() { return false; }
        @Override public void setProgress(float progress) {}
        @Override public void setProgress(Floatp progress) {}
        @Override public void snapProgress() {}
        @Override public void setText(String text) { Log.info("[Load] @", text); }
        @Override public void setText(String text, Color color) { Log.info("[Load] @", text); }
    }

    public static class HeadlessChatFragment extends ChatFragment {
        public CopyOnWriteArrayList<String> chatLog;

        @Override public void addMessage(String message) {
            String clean = Strings.stripColors(message == null ? "" : message);
            Log.info("[Chat] @", clean);
            if (chatLog != null) {
                chatLog.add(clean);
                while (chatLog.size() > 100) chatLog.remove(0);
            }
        }
        @Override public void clearMessages() {}
        @Override public boolean shown() { return false; }
    }

    public static class HeadlessJoinDialog extends JoinDialog {
        @Override public void hide() {}
        @Override public void connect(String ip, int port) { Log.info("[Join] Redirect requested to @:@", ip, port); }
        @Override public void reconnect() { Log.info("[Join] Reconnect requested"); }
    }

    public static class HeadlessGameOverDialog extends GameOverDialog {
        @Override public void show(Team winner) { Log.info("[GameOver] Winner: @", winner); }
    }

    public static class HeadlessSoundControl extends SoundControl {
        @Override public boolean isPlaying() { return false; }
        @Override public void playMusic(arc.audio.Music music, boolean interrupt) {}
    }

    public static class HeadlessInputHandler extends InputHandler {
        @Override public void getSyncedPlans(Seq<BuildPlan> out) {}
        @Override public void useSchematic(mindustry.game.Schematic schem, boolean checkHidden) {}
    }
}
