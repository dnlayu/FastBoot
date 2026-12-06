// This file is part of FastBoot.
//
// Licensed under the PolyForm Shield License 1.0.0
// (https://polyformproject.org/licenses/shield/1.0.0).

package net.dnlayu.fastboot.prefetch.probe;

/**
 * U4 dry-run probe: an unloaded FastBoot superclass (the supertypes-first path) and a {@code java.*} interface the
 * game loader is unlikely to have initiated yet (the initiate path). Never referenced by any class.
 */
abstract class Probe extends ProbeBase implements java.util.function.DoubleToLongFunction {
}
