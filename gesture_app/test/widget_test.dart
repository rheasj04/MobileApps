import 'package:flutter_test/flutter_test.dart';
import 'package:gesture_app/stats_store.dart';

void main() {
  test('RunStats averages', () {
    const s = RunStats(runs: 4, correct: 3, sumInferenceMs: 40, sumTotalMs: 200);
    expect(s.accuracy, 0.75);
    expect(s.avgInferenceMs, 10);
    expect(s.avgTotalMs, 50);
    expect(const RunStats().accuracy, 0);
  });
}
