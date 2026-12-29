import 'package:flutter/services.dart';

/// Result returned by the native (Kotlin) pipeline for one video.
class ClassificationResult {
  final int classIndex;
  final double confidence;
  final List<double> probabilities;

  /// Whole native step: frame sampling + landmarks + normalization + model, in ms.
  final double inferenceMs;

  /// Per-stage breakdown in ms (extractMs, decodeCpuMs, landmarkCpuMs, normalizeMs, modelMs).
  final Map<String, double> timings;

  /// Frames (of 32) where body / hand_0 / hand_1 were detected.
  final Map<String, int> detections;

  final bool modelPresent;
  final bool isDummy;

  const ClassificationResult({
    required this.classIndex,
    required this.confidence,
    required this.probabilities,
    required this.inferenceMs,
    required this.timings,
    required this.detections,
    required this.modelPresent,
    required this.isDummy,
  });

  factory ClassificationResult.fromMap(Map<Object?, Object?> m) {
    Map<String, T> typed<T>(Object? raw, T Function(num) conv) => {
          for (final e in ((raw as Map?) ?? const {}).entries)
            e.key as String: conv(e.value as num),
        };
    return ClassificationResult(
      classIndex: m['classIndex'] as int,
      confidence: (m['confidence'] as num).toDouble(),
      probabilities: (m['probabilities'] as List).map((e) => (e as num).toDouble()).toList(),
      inferenceMs: (m['inferenceMs'] as num).toDouble(),
      timings: typed(m['timings'], (v) => v.toDouble()),
      detections: typed(m['detections'], (v) => v.toInt()),
      modelPresent: m['modelPresent'] as bool,
      isDummy: m['isDummy'] as bool,
    );
  }
}

/// Result of the debug run on assets/ref_input.json (model step only).
class RefResult {
  final int classIndex;
  final double confidence;

  /// Label from the JSON: usually an int class index, but may be a string.
  final Object? label;
  final double modelMs;
  final String inputType;
  final double inputScale;
  final int inputZeroPoint;

  const RefResult({
    required this.classIndex,
    required this.confidence,
    required this.label,
    required this.modelMs,
    required this.inputType,
    required this.inputScale,
    required this.inputZeroPoint,
  });

  factory RefResult.fromMap(Map<Object?, Object?> m) => RefResult(
        classIndex: m['classIndex'] as int,
        confidence: (m['confidence'] as num).toDouble(),
        label: m['label'],
        modelMs: (m['modelMs'] as num).toDouble(),
        inputType: m['inputType'] as String,
        inputScale: (m['inputScale'] as num).toDouble(),
        inputZeroPoint: m['inputZeroPoint'] as int,
      );
}

/// Dart side of the `gesture_app/classifier` platform channel.
class GestureClassifier {
  static const _channel = MethodChannel('gesture_app/classifier');

  /// Classifies the video at [videoPath]. Throws [PlatformException] on failure.
  static Future<ClassificationResult> classify(String videoPath) async {
    final raw = await _channel.invokeMapMethod<Object?, Object?>('classify', {'videoPath': videoPath});
    if (raw == null) {
      throw PlatformException(code: 'EMPTY', message: 'Classifier returned nothing');
    }
    return ClassificationResult.fromMap(raw);
  }

  /// Debug: runs only the model on assets/ref_input.json.
  static Future<RefResult> classifyRef() async {
    final raw = await _channel.invokeMapMethod<Object?, Object?>('classifyRef');
    if (raw == null) {
      throw PlatformException(code: 'EMPTY', message: 'Classifier returned nothing');
    }
    return RefResult.fromMap(raw);
  }
}
