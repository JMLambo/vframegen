package io.github.jmlambo.vframegen;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * Gnetum caches the Xaero minimap HUD ("xaerohud:hud") and redraws it only every few frames, which
 * stops VFrameGen from moving the map and waypoint labels smoothly. When both mods are installed, this
 * turns that one Gnetum entry OFF in config/gnetum.json. Gnetum reads its config at startup, so a
 * change takes effect after one restart.
 */
final class GnetumCompat {
    private static final String ENTRY = "xaerohud:hud";

    private GnetumCompat() {}

    static void apply() {
        if (!VFrameGen.config().autoCompat) return;
        FabricLoader loader = FabricLoader.getInstance();
        if (!loader.isModLoaded("gnetum") || !loader.isModLoaded("xaerominimap")) return;
        try {
            Path file = loader.getConfigDir().resolve("gnetum.json");
            if (!Files.isRegularFile(file)) {
                VFrameGen.LOGGER.info("Gnetum has no config/gnetum.json yet; not changing it. Restart once after Gnetum has created it.");
                return;
            }
            JsonObject root;
            try (Reader r = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                JsonElement parsed = JsonParser.parseReader(r);
                if (!parsed.isJsonObject()) return;
                root = parsed.getAsJsonObject();
            }
            JsonObject map = child(root, "map");
            JsonObject enabled = child(child(map, ENTRY), "enabled");
            JsonElement current = enabled.get("value");
            if (current != null && !(current.isJsonPrimitive() && current.getAsJsonPrimitive().isString())) throw new IllegalStateException("unexpected \"value\"");
            if (current != null && "OFF".equalsIgnoreCase(current.getAsString())) return;
            enabled.addProperty("value", "OFF");

            Gson gson = new GsonBuilder().setPrettyPrinting().serializeNulls().create();
            Path tmp = file.resolveSibling("gnetum.json.vframegen.tmp");
            try (Writer w = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8)) {
                gson.toJson(root, w);
            }
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            VFrameGen.LOGGER.info("Turned off Gnetum's \"{}\" caching in config/gnetum.json so the Xaero minimap "
                    + "can move smoothly in generated frames. Restart the game once for it to take effect.", ENTRY);
        } catch (IOException | RuntimeException e) {
            VFrameGen.LOGGER.warn("Could not update Gnetum's config; set \"{}\" to OFF by hand: {}", ENTRY, e.toString());
        }
    }

    private static JsonObject child(JsonObject parent, String key) {
        JsonElement e = parent.get(key);
        if (e != null && e.isJsonObject()) return e.getAsJsonObject();
        if (e != null) throw new IllegalStateException("\"" + key + "\" is not an object");
        JsonObject made = new JsonObject();
        parent.add(key, made);
        return made;
    }
}
