import 'package:flutter/foundation.dart';
import 'package:shared_preferences/shared_preferences.dart';

/// Running totals across all saved runs, persisted between app launches.
class RunStats {
  final int runs;
  final int correct;
  final double sumInferenceMs; // native classify() time
  final double sumTotalMs; // "video loaded" -> "result shown"

  const RunStats({
    this.runs = 0,
    this.correct = 0,
    this.sumInferenceMs = 0,
    this.sumTotalMs = 0,
  });

  double get accuracy => runs == 0 ? 0 : correct / runs;
  double get avgInferenceMs => runs == 0 ? 0 : sumInferenceMs / runs;
  double get avgTotalMs => runs == 0 ? 0 : sumTotalMs / runs;
}

/// Loads, updates and resets [RunStats]. Listen to [stats] to rebuild UI.
class StatsStore {
  StatsStore._();
  static final StatsStore instance = StatsStore._();

  static const _kRuns = 'stats.runs';
  static const _kCorrect = 'stats.correct';
  static const _kSumInf = 'stats.sumInferenceMs';
  static const _kSumTotal = 'stats.sumTotalMs';

  final ValueNotifier<RunStats> stats = ValueNotifier(const RunStats());

  Future<void> load() async {
    final p = await SharedPreferences.getInstance();
    stats.value = RunStats(
      runs: p.getInt(_kRuns) ?? 0,
      correct: p.getInt(_kCorrect) ?? 0,
      sumInferenceMs: p.getDouble(_kSumInf) ?? 0,
      sumTotalMs: p.getDouble(_kSumTotal) ?? 0,
    );
  }

  Future<void> addRun({
    required bool correct,
    required double inferenceMs,
    required double totalMs,
  }) async {
    final s = stats.value;
    final next = RunStats(
      runs: s.runs + 1,
      correct: s.correct + (correct ? 1 : 0),
      sumInferenceMs: s.sumInferenceMs + inferenceMs,
      sumTotalMs: s.sumTotalMs + totalMs,
    );
    await _save(next);
  }

  Future<void> reset() => _save(const RunStats());

  Future<void> _save(RunStats s) async {
    final p = await SharedPreferences.getInstance();
    await p.setInt(_kRuns, s.runs);
    await p.setInt(_kCorrect, s.correct);
    await p.setDouble(_kSumInf, s.sumInferenceMs);
    await p.setDouble(_kSumTotal, s.sumTotalMs);
    stats.value = s;
  }
}
