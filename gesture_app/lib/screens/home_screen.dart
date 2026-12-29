import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:image_picker/image_picker.dart';

import '../classifier_channel.dart';
import '../labels.dart';
import '../stats_store.dart';
import 'classify_screen.dart';
import 'record_screen.dart';

class HomeScreen extends StatefulWidget {
  const HomeScreen({super.key});

  @override
  State<HomeScreen> createState() => _HomeScreenState();
}

class _HomeScreenState extends State<HomeScreen> {
  bool _picking = false;

  Future<void> _pickFromGallery() async {
    if (_picking) return;
    setState(() => _picking = true);
    try {
      final file = await ImagePicker().pickVideo(source: ImageSource.gallery);
      if (file == null || !mounted) return;
      // "Video loaded": the picked file is now available to the app.
      final clock = Stopwatch()..start();
      await Navigator.of(context).push(MaterialPageRoute(
        builder: (_) => ClassifyScreen(videoPath: file.path, loadedClock: clock),
      ));
    } catch (e) {
      if (mounted) {
        ScaffoldMessenger.of(context)
            .showSnackBar(SnackBar(content: Text('Could not pick video: $e')));
      }
    } finally {
      if (mounted) setState(() => _picking = false);
    }
  }

  /// Runs only the model step on assets/ref_input.json and shows predicted vs true label.
  Future<void> _runRefInput() async {
    String title;
    String body;
    try {
      final r = await GestureClassifier.classifyRef();
      final label = r.label;
      final trueName = label is int && label >= 0 && label < kGestureLabels.length
          ? '${kGestureLabels[label]} (index $label)'
          : '${label ?? 'not given'}';
      final match = label is int ? (label == r.classIndex ? '✓ match' : '✗ mismatch') : '';
      title = 'Reference input $match';
      body = 'Predicted: ${kGestureLabels[r.classIndex]} (index ${r.classIndex}), '
          '${(r.confidence * 100).toStringAsFixed(1)}%\n'
          'True label: $trueName\n\n'
          'Model step: ${r.modelMs.toStringAsFixed(2)} ms\n'
          'Input: ${r.inputType}, scale ${r.inputScale}, zero-point ${r.inputZeroPoint}';
    } on PlatformException catch (e) {
      title = 'Reference input failed';
      body = '${e.code}: ${e.message}';
    }
    if (!mounted) return;
    await showDialog<void>(
      context: context,
      builder: (ctx) => AlertDialog(
        title: Text(title),
        content: Text(body),
        actions: [TextButton(onPressed: () => Navigator.pop(ctx), child: const Text('OK'))],
      ),
    );
  }

  Future<void> _confirmReset() async {
    final ok = await showDialog<bool>(
      context: context,
      builder: (ctx) => AlertDialog(
        title: const Text('Reset statistics?'),
        content: const Text('This clears all saved runs and averages.'),
        actions: [
          TextButton(onPressed: () => Navigator.pop(ctx, false), child: const Text('Cancel')),
          FilledButton(onPressed: () => Navigator.pop(ctx, true), child: const Text('Reset')),
        ],
      ),
    );
    if (ok == true) await StatsStore.instance.reset();
  }

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      appBar: AppBar(
        title: const Text('Gesture Classifier'),
        actions: [
          IconButton(
            tooltip: 'Reset statistics',
            icon: const Icon(Icons.restart_alt),
            onPressed: _confirmReset,
          ),
        ],
      ),
      body: ListView(
        padding: const EdgeInsets.all(16),
        children: [
          const _StatsCard(),
          const SizedBox(height: 24),
          FilledButton.icon(
            icon: const Icon(Icons.videocam),
            label: const Text('Record video'),
            style: FilledButton.styleFrom(minimumSize: const Size.fromHeight(56)),
            onPressed: () => Navigator.of(context)
                .push(MaterialPageRoute(builder: (_) => const RecordScreen())),
          ),
          const SizedBox(height: 12),
          OutlinedButton.icon(
            icon: _picking
                ? const SizedBox.square(dimension: 18, child: CircularProgressIndicator(strokeWidth: 2))
                : const Icon(Icons.video_library),
            label: const Text('Pick video from gallery'),
            style: OutlinedButton.styleFrom(minimumSize: const Size.fromHeight(56)),
            onPressed: _picking ? null : _pickFromGallery,
          ),
          const SizedBox(height: 32),
          TextButton.icon(
            icon: const Icon(Icons.bug_report_outlined),
            label: const Text('Debug: run model on ref_input.json'),
            onPressed: _runRefInput,
          ),
        ],
      ),
    );
  }
}

class _StatsCard extends StatelessWidget {
  const _StatsCard();

  @override
  Widget build(BuildContext context) {
    final text = Theme.of(context).textTheme;
    return ValueListenableBuilder<RunStats>(
      valueListenable: StatsStore.instance.stats,
      builder: (context, s, _) => Card(
        child: Padding(
          padding: const EdgeInsets.all(16),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Text('Running statistics', style: text.titleMedium),
              const SizedBox(height: 12),
              _row('Runs', '${s.runs}'),
              _row('Accuracy',
                  s.runs == 0 ? '–' : '${(s.accuracy * 100).toStringAsFixed(1)}%  (${s.correct}/${s.runs})'),
              _row('Avg inference time', s.runs == 0 ? '–' : '${s.avgInferenceMs.toStringAsFixed(1)} ms'),
              _row('Avg total time', s.runs == 0 ? '–' : '${s.avgTotalMs.toStringAsFixed(1)} ms'),
            ],
          ),
        ),
      ),
    );
  }

  Widget _row(String k, String v) => Padding(
        padding: const EdgeInsets.symmetric(vertical: 3),
        child: Row(
          mainAxisAlignment: MainAxisAlignment.spaceBetween,
          children: [Text(k), Text(v, style: const TextStyle(fontWeight: FontWeight.w600))],
        ),
      );
}
