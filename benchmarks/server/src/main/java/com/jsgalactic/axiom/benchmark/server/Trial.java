package com.jsgalactic.axiom.benchmark.server;

import com.jsgalactic.axiom.benchmark.server.CorrectnessGates.GateResult;
import java.util.List;
import java.util.Map;

/**
 * One retained trial attempt, including failures and interruptions.
 *
 * @param index position in the paired order, starting at one
 * @param label run label from the command line
 * @param variant configuration under test
 * @param status completed, interrupted or failed
 * @param reason explanation when the attempt did not complete
 * @param settings fixed settings of this trial
 * @param gates correctness results collected before timing
 * @param client client accounting derived from retained samples, or null on failure
 * @param before process resource snapshot before the measured window
 * @param after process resource snapshot after the measured window
 * @param samplesFile name of the raw per-request CSV, or null when no measurement ran
 */
record Trial(
    int index,
    String label,
    Variant variant,
    String status,
    String reason,
    Map<String, String> settings,
    List<GateResult> gates,
    Statistics.Summary client,
    Environment.Resources before,
    Environment.Resources after,
    String samplesFile) {}
