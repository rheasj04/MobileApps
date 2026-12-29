Assets used by the Kotlin pipeline (android/.../PipelineConfig.kt):
  gesture_int8.tflite        YOUR model, input [1,32,108] int8, output 10 classes   <- add this
  ref_input.json             debug: {"input": 32x108 already-normalized floats, "label": <class index>}  <- add this
  pose_landmarker_full.task  MediaPipe Pose Landmarker (full), from Google
  hand_landmarker.task       MediaPipe Hand Landmarker, from Google
