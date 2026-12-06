// This file is part of FastBoot.
//
// Licensed under the PolyForm Shield License 1.0.0
// (https://polyformproject.org/licenses/shield/1.0.0).

package net.dnlayu.fastboot.prefetch.probe;

/**
 * U4 dry-run probe (design §3.2): never referenced by any class, only named as a string, so the game loader has not
 * loaded it when M0 runs phase A + B on {@link Probe}. Its own package makes the dry run define a package too.
 */
abstract class ProbeBase {
}
