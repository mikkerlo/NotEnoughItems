package codechicken.nei;

import java.util.HashMap;

import net.minecraft.client.gui.inventory.GuiChest;
import net.minecraft.client.gui.inventory.GuiContainer;

import codechicken.nei.api.API;
import codechicken.nei.api.IBookmarkContainerHandler;

public class BookmarkContainerInfo {

    private static final HashMap<Class<? extends GuiContainer>, IBookmarkContainerHandler> handlerMap = new HashMap<>();

    public static void registerBookmarkContainerHandler(Class<? extends GuiContainer> classz,
            IBookmarkContainerHandler handler) {
        handlerMap.put(classz, handler);
    }

    public static boolean hasBookmarkContainerHandler(Class<? extends GuiContainer> classz) {
        return handlerMap.containsKey(classz);
    }

    /**
     * Handlers that replace whatever another mod registered for that GUI class, looked up by class name so the
     * registration order does not matter. The Tinkers' Construct Crafting Station handler moves one item per three
     * clicks, and the server regularly rejects part of that burst, leaving the stack on the cursor.
     * <p>
     * Workaround: this replaces TConstruct's registration silently. Remove the entry once TConstruct's own handler is
     * fixed (NEITConstructBookmarkContainerHandler.moveItems).
     */
    private static final HashMap<String, IBookmarkContainerHandler> overrideByClassName = new HashMap<>();

    static {
        overrideByClassName.put("tconstruct.tools.gui.CraftingStationGui", new CompactBookmarkContainerHandler());
    }

    public static IBookmarkContainerHandler getBookmarkContainerHandler(GuiContainer gui) {
        if (gui != null) {
            final IBookmarkContainerHandler override = overrideByClassName.get(gui.getClass().getName());
            return override != null ? override : handlerMap.get(gui.getClass());
        }
        return null;
    }

    public static void load() {
        API.registerBookmarkContainerHandler(GuiChest.class, new DefaultBookmarkContainerHandler());
    }
}
