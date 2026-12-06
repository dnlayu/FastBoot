package net.dnlayu.fbprobe.fabric;

import net.dnlayu.fbprobe.LightProbe;
import net.dnlayu.fbprobe.LoaderInfo;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.ModContainer;

import java.util.Map;
import java.util.TreeMap;

/** Fabric entry point (no Fabric API). Fabric only: NeoForge nodes never compile this package. */
public final class ProbeFabric implements ClientModInitializer {
    @Override
    public void onInitializeClient() {
        LightProbe.loader = new LoaderInfo() {
            @Override
            public String name() {
                return "fabric";
            }

            @Override
            public Map<String, String> mods() {
                Map<String, String> out = new TreeMap<>();
                for (ModContainer mod : FabricLoader.getInstance().getAllMods()) {
                    out.put(mod.getMetadata().getId(), mod.getMetadata().getVersion().getFriendlyString());
                }
                return out;
            }
        };
        LightProbe.onInit();
    }
}
