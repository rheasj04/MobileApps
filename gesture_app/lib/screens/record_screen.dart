import 'dart:io';

import 'package:camera/camera.dart';
import 'package:flutter/material.dart';
import 'package:path_provider/path_provider.dart';

import 'classify_screen.dart';

/// Records a video with the in-app camera and saves it to
/// `<app documents>/videos/gesture_<timestamp>.mp4`, then opens the classifier.
class RecordScreen extends StatefulWidget {
  const RecordScreen({super.key});

  @override
  State<RecordScreen> createState() => _RecordScreenState();
}

class _RecordScreenState extends State<RecordScreen> with WidgetsBindingObserver {
  List<CameraDescription> _cameras = [];
  CameraController? _controller;
  int _cameraIndex = 0;
  bool _recording = false;
  bool _saving = false;
  String? _error;
  final Stopwatch _recClock = Stopwatch();

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    _init();
  }

  Future<void> _init() async {
    try {
      _cameras = await availableCameras();
      if (_cameras.isEmpty) {
        setState(() => _error = 'No camera found on this device.');
        return;
      }
      // Prefer the front camera: signers usually film themselves.
      final front = _cameras.indexWhere((c) => c.lensDirection == CameraLensDirection.front);
      _cameraIndex = front >= 0 ? front : 0;
      await _openCamera();
    } on CameraException catch (e) {
      setState(() => _error = _describe(e));
    }
  }

  Future<void> _openCamera() async {
    final old = _controller;
    _controller = null;
    if (mounted) setState(() {});
    await old?.dispose();

    final c = CameraController(
      _cameras[_cameraIndex],
      ResolutionPreset.medium,
      enableAudio: false, // sign gestures: no mic needed
    );
    try {
      await c.initialize();
      if (!mounted) {
        await c.dispose();
        return;
      }
      setState(() {
        _controller = c;
        _error = null;
      });
    } on CameraException catch (e) {
      await c.dispose();
      if (mounted) setState(() => _error = _describe(e));
    }
  }

  String _describe(CameraException e) {
    if (e.code.contains('AccessDenied') || e.code.contains('Permission')) {
      return 'Camera permission denied. Allow it in Settings > Apps > gesture_app > Permissions.';
    }
    return 'Camera error: ${e.code} ${e.description ?? ''}';
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    final c = _controller;
    if (state == AppLifecycleState.inactive) {
      if (c != null && c.value.isInitialized && !_recording) {
        _controller = null;
        c.dispose();
        if (mounted) setState(() {});
      }
    } else if (state == AppLifecycleState.resumed) {
      if (_controller == null && _cameras.isNotEmpty) _openCamera();
    }
  }

  Future<void> _toggleRecording() async {
    final c = _controller;
    if (c == null || !c.value.isInitialized || _saving) return;

    if (!_recording) {
      try {
        await c.startVideoRecording();
        _recClock
          ..reset()
          ..start();
        setState(() => _recording = true);
        _tick();
      } on CameraException catch (e) {
        _snack('Could not start recording: ${e.description}');
      }
      return;
    }

    setState(() {
      _recording = false;
      _saving = true;
    });
    _recClock.stop();
    try {
      final xfile = await c.stopVideoRecording();
      final dir = Directory('${(await getApplicationDocumentsDirectory()).path}/videos');
      await dir.create(recursive: true);
      final ts = DateTime.now().toIso8601String().replaceAll(RegExp(r'[:.]'), '-');
      final dest = '${dir.path}/gesture_$ts.mp4';
      await xfile.saveTo(dest);
      try {
        await File(xfile.path).delete(); // remove the temp copy
      } catch (_) {}

      if (!mounted) return;
      // "Video loaded": the saved file is now available to the app.
      final clock = Stopwatch()..start();
      await Navigator.of(context).pushReplacement(MaterialPageRoute(
        builder: (_) => ClassifyScreen(videoPath: dest, loadedClock: clock),
      ));
    } on CameraException catch (e) {
      _snack('Could not stop recording: ${e.description}');
    } catch (e) {
      _snack('Could not save video: $e');
    } finally {
      if (mounted) setState(() => _saving = false);
    }
  }

  void _tick() {
    Future.delayed(const Duration(milliseconds: 200), () {
      if (mounted && _recording) {
        setState(() {});
        _tick();
      }
    });
  }

  void _snack(String msg) {
    if (mounted) ScaffoldMessenger.of(context).showSnackBar(SnackBar(content: Text(msg)));
  }

  Future<void> _switchCamera() async {
    if (_cameras.length < 2 || _recording) return;
    _cameraIndex = (_cameraIndex + 1) % _cameras.length;
    await _openCamera();
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    _controller?.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final c = _controller;
    final secs = _recClock.elapsed.inMilliseconds / 1000;

    return Scaffold(
      backgroundColor: Colors.black,
      appBar: AppBar(
        title: const Text('Record gesture'),
        actions: [
          if (_cameras.length > 1)
            IconButton(
              tooltip: 'Switch camera',
              icon: const Icon(Icons.cameraswitch),
              onPressed: _recording ? null : _switchCamera,
            ),
        ],
      ),
      body: Column(
        children: [
          Expanded(
            child: Center(
              child: _error != null
                  ? Padding(
                      padding: const EdgeInsets.all(24),
                      child: Text(_error!, style: const TextStyle(color: Colors.white), textAlign: TextAlign.center),
                    )
                  : (c == null || !c.value.isInitialized)
                      ? const CircularProgressIndicator()
                      : CameraPreview(c),
            ),
          ),
          Container(
            color: Colors.black,
            padding: const EdgeInsets.symmetric(vertical: 20),
            child: Column(
              children: [
                Text(
                  _saving ? 'Saving…' : (_recording ? '● REC  ${secs.toStringAsFixed(1)} s' : 'Tap to record'),
                  style: TextStyle(color: _recording ? Colors.redAccent : Colors.white70),
                ),
                const SizedBox(height: 12),
                GestureDetector(
                  onTap: _toggleRecording,
                  child: Container(
                    width: 76,
                    height: 76,
                    decoration: BoxDecoration(
                      shape: BoxShape.circle,
                      border: Border.all(color: Colors.white, width: 4),
                    ),
                    child: Center(
                      child: AnimatedContainer(
                        duration: const Duration(milliseconds: 150),
                        width: _recording ? 30 : 58,
                        height: _recording ? 30 : 58,
                        decoration: BoxDecoration(
                          color: (c == null || _saving) ? Colors.grey : Colors.red,
                          borderRadius: BorderRadius.circular(_recording ? 6 : 29),
                        ),
                      ),
                    ),
                  ),
                ),
              ],
            ),
          ),
        ],
      ),
    );
  }
}
