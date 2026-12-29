import 'dart:io';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import '../classifier_channel.dart';
import '../labels.dart';
import '../stats_store.dart';

/// Classifies [videoPath] as soon as it opens.
///
/// Total elapsed time = from "video loaded" ([loadedClock] is started by the
/// caller the moment the video file becomes available, i.e. right after the
/// recording is saved or the gallery picker returns) to "result shown" (the
/// first frame that paints the prediction).
class ClassifyScreen extends StatefulWidget {
  final String videoPath;
  final Stopwatch loadedClock;

  const ClassifyScreen({super.key, required this.videoPath, required this.loadedClock});

  @override
  State<ClassifyScreen> createState() => _ClassifyScreenState();
}

class _ClassifyScreenState extends State<ClassifyScreen> {
  ClassificationResult? _result;
  String? _error;
  double? _totalMs;
  int? _trueLabel;
  bool _saved = false;

  @override
  void initState() {
    super.initState();
    _classify();
  }

  Future<void> _classify() async {
    try {
      final r = await GestureClassifier.classify(widget.videoPath);
      if (!mounted) return;
      setState(() => _result = r);
      // Stop the clock once the frame showing the result has been rendered.
      WidgetsBinding.instance.addPostFrameCallback((_) {
        widget.loadedClock.stop();
        if (mounted) {
          setState(() => _totalMs = widget.loadedClock.elapsedMicroseconds / 1000);
        }
      });
    } on PlatformException catch (e) {
      widget.loadedClock.stop();
      if (mounted) setState(() => _error = '${e.code}: ${e.message}');
    }
  }

  Future<void> _saveRun() async {
    final r = _result;
    final t = _totalMs;
    if (r == null || t == null || _trueLabel == null || _saved) return;
    await StatsStore.instance.addRun(
      correct: r.classIndex == _trueLabel,
      inferenceMs: r.inferenceMs,
      totalMs: t,
    );
    if (mounted) setState(() => _saved = true);
  }

  @override
  Widget build(BuildContext context) {
    final text = Theme.of(context).textTheme;
    final r = _result;
    final file = File(widget.videoPath);
    final sizeKb = file.existsSync() ? (file.lengthSync() / 1024).toStringAsFixed(0) : '?';

    return Scaffold(
      appBar: AppBar(title: const Text('Classify')),
      body: ListView(
        padding: const EdgeInsets.all(16),
        children: [
          Text(file.uri.pathSegments.last, style: text.bodySmall),
          Text('$sizeKb KB', style: text.bodySmall),
          const SizedBox(height: 16),

          if (_error != null)
            Card(
              color: Theme.of(context).colorScheme.errorContainer,
              child: Padding(padding: const EdgeInsets.all(16), child: Text(_error!)),
            )
          else if (r == null)
            const Padding(
              padding: EdgeInsets.all(32),
              child: Center(child: CircularProgressIndicator()),
            )
          else ...[
            if (r.isDummy)
              _banner(context,
                  'DUMMY MODEL: predictions are placeholders.'
                  '${r.modelPresent ? '' : ' (gesture_int8.tflite not bundled)'}'),
            Card(
              child: Padding(
                padding: const EdgeInsets.all(16),
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Text('Predicted class', style: text.labelLarge),
                    const SizedBox(height: 4),
                    Text(kGestureLabels[r.classIndex], style: text.headlineMedium),
                    Text('confidence ${(r.confidence * 100).toStringAsFixed(1)}%'),
                    const Divider(height: 24),
                    _row('Total time (loaded → shown)',
                        _totalMs == null ? '…' : '${_totalMs!.toStringAsFixed(1)} ms'),
                    _row('Inference time (native, whole step)', '${r.inferenceMs.toStringAsFixed(1)} ms'),
                    if (r.timings.isNotEmpty) ...[
                      const SizedBox(height: 8),
                      Text(
                        'frames+landmarks ${_ms(r.timings['extractMs'])} · '
                        'normalize ${_ms(r.timings['normalizeMs'])} · '
                        'model ${_ms(r.timings['modelMs'])}\n'
                        '(decode CPU ${_ms(r.timings['decodeCpuMs'])}, '
                        'MediaPipe CPU ${_ms(r.timings['landmarkCpuMs'])})',
                        style: text.bodySmall,
                      ),
                    ],
                    if (r.detections.isNotEmpty)
                      Text(
                        'Detected in 32 frames: body ${r.detections['body']}, '
                        'hand_0 ${r.detections['hand0']}, hand_1 ${r.detections['hand1']}',
                        style: text.bodySmall,
                      ),
                  ],
                ),
              ),
            ),
            const SizedBox(height: 16),
            DropdownButtonFormField<int>(
              initialValue: _trueLabel,
              decoration: const InputDecoration(
                labelText: 'True label',
                border: OutlineInputBorder(),
              ),
              items: [
                for (var i = 0; i < kGestureLabels.length; i++)
                  DropdownMenuItem(value: i, child: Text(kGestureLabels[i])),
              ],
              onChanged: _saved ? null : (v) => setState(() => _trueLabel = v),
            ),
            const SizedBox(height: 12),
            FilledButton.icon(
              icon: Icon(_saved ? Icons.check : Icons.save),
              label: Text(_saved ? 'Saved to statistics' : 'Save run to statistics'),
              onPressed: (_trueLabel == null || _totalMs == null || _saved) ? null : _saveRun,
            ),
            if (_saved && _trueLabel != null) ...[
              const SizedBox(height: 12),
              Text(
                r.classIndex == _trueLabel ? '✓ Correct' : '✗ Incorrect',
                textAlign: TextAlign.center,
                style: text.titleMedium?.copyWith(
                  color: r.classIndex == _trueLabel ? Colors.green : Colors.red,
                ),
              ),
            ],
          ],
          const SizedBox(height: 24),
          ValueListenableBuilder<RunStats>(
            valueListenable: StatsStore.instance.stats,
            builder: (context, s, _) => Text(
              s.runs == 0
                  ? 'No runs saved yet.'
                  : 'Running: ${s.runs} runs · accuracy ${(s.accuracy * 100).toStringAsFixed(1)}% · '
                      'avg inference ${s.avgInferenceMs.toStringAsFixed(1)} ms · '
                      'avg total ${s.avgTotalMs.toStringAsFixed(1)} ms',
              style: text.bodySmall,
              textAlign: TextAlign.center,
            ),
          ),
        ],
      ),
    );
  }

  String _ms(double? v) => v == null ? '–' : '${v.toStringAsFixed(0)} ms';

  Widget _banner(BuildContext context, String msg) => Container(
        margin: const EdgeInsets.only(bottom: 12),
        padding: const EdgeInsets.all(10),
        decoration: BoxDecoration(
          color: Colors.amber.shade100,
          borderRadius: BorderRadius.circular(8),
        ),
        child: Text(msg, style: const TextStyle(fontSize: 13)),
      );

  Widget _row(String k, String v) => Padding(
        padding: const EdgeInsets.symmetric(vertical: 3),
        child: Row(
          mainAxisAlignment: MainAxisAlignment.spaceBetween,
          children: [Flexible(child: Text(k)), Text(v, style: const TextStyle(fontWeight: FontWeight.w600))],
        ),
      );
}
