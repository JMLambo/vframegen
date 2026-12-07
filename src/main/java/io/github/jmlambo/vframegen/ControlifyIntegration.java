package io.github.jmlambo.vframegen;

import dev.isxander.controlify.api.ControlifyApi;
import dev.isxander.controlify.api.ControlifyEntrypoint;
import dev.isxander.controlify.api.action.Action;
import dev.isxander.controlify.api.action.ActionAccessor;
import dev.isxander.controlify.api.action.ActionEvents;
import dev.isxander.controlify.api.action.ActionSpec;
import dev.isxander.controlify.api.action.BuiltinActionLayers;
import dev.isxander.controlify.api.controller.Controller;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;

/**
 * Controller buttons through Controlify 4: debug capture (F8) and frame generation on/off (F9).
 * Unbound by default (pick a button under Controlify's controls, VFrameGen category). Only loaded
 * when Controlify is installed.
 */
public final class ControlifyIntegration implements ControlifyEntrypoint {
    private static ActionAccessor capture;
    private static ActionAccessor toggle;

    @Override
    public void onControlifyInitialize() {
        Component category = Component.translatable("key.category.vframegen.main");
        ActionEvents.REGISTER_ACTIONS.subscribeForever(registry -> {
            capture = registry.register(ActionSpec.builder()
                    .id(Identifier.fromNamespaceAndPath(VFrameGen.MOD_ID, "capture"))
                    .name(Component.translatable("key.vframegen.capture"))
                    .description(Component.translatable("vframegen.controller.capture.description"))
                    .category(category)
                    .layer(BuiltinActionLayers.IN_GAME)
                    .build());
            toggle = registry.register(ActionSpec.builder()
                    .id(Identifier.fromNamespaceAndPath(VFrameGen.MOD_ID, "toggle"))
                    .name(Component.translatable("key.vframegen.toggle"))
                    .description(Component.translatable("vframegen.controller.toggle.description"))
                    .category(category)
                    .layer(BuiltinActionLayers.IN_GAME)
                    .build());
        });

        ClientTickEvents.END_CLIENT_TICK.register(mc ->
                ControlifyApi.get().getCurrentController().ifPresent(controller -> {
                    if (pressed(capture, controller)) VFrameGen.requestCapture(mc);
                    if (pressed(toggle, controller)) VFrameGen.toggle(mc);
                }));
    }

    private static boolean pressed(ActionAccessor accessor,
                                   Controller controller) {
        if (accessor == null) return false;
        Action action = accessor.onOrNull(controller);
        return action != null && action.pulse().consumeAllPulses();
    }
}
