package net.dnlayu.fbval.neoforge;

import net.dnlayu.fbval.Val;
import net.neoforged.fml.common.Mod;

/** NeoForge entry point (test harness only). */
@Mod("fbval")
public final class ValNeoForge {
    public ValNeoForge() {
        Val.loader = "neoforge";
        Val.onInit();
    }
}
