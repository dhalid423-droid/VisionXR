# Assets

Place the MediaPipe hand-landmarker model here as `hand_landmarker.task`
(it is ~8 MB and not vendored in git):

    https://storage.googleapis.com/mediapipe-models/hand_landmarker/hand_landmarker/float16/1/hand_landmarker.task

Windows (PowerShell, from this folder):

    curl.exe -L -o hand_landmarker.task https://storage.googleapis.com/mediapipe-models/hand_landmarker/hand_landmarker/float16/1/hand_landmarker.task

Without it the app still runs: `MediaPipeHandTracker` creation fails in
MainActivity and the status line says the model is unavailable
(camera + sensor pose still work).
