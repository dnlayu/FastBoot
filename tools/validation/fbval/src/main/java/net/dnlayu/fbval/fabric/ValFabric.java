package net.dnlayu.fbval.fabric;

import net.dnlayu.fbval.Val;
import net.fabricmc.api.ClientModInitializer;

/** Fabric entry point (no Fabric API; test harness only). */
public final class ValFabric implements ClientModInitializer {
    @Override
    public void onInitializeClient() {
        Val.loader = "fabric";
        Val.onInit();
    }
}
