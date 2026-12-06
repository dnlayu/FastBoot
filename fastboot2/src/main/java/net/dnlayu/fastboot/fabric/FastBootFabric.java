// This file is part of FastBoot.
//
// Licensed under the PolyForm Shield License 1.0.0
// (https://polyformproject.org/licenses/shield/1.0.0).

package net.dnlayu.fastboot.fabric;

import net.dnlayu.fastboot.FastBoot;
import net.fabricmc.api.ClientModInitializer;

/**
 * Fabric entry point. Deliberately empty, like the NeoForge one: every hook is a
 * vanilla-class mixin (see fastboot.mixins.json), so both loaders run the same code.
 * Fabric only: the NeoForge nodes never compile this package.
 */
public final class FastBootFabric implements ClientModInitializer {
    @Override
    public void onInitializeClient() {
        FastBoot.logStartup();
    }
}
