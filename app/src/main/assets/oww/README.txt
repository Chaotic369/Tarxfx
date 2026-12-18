Put the openWakeWord TensorFlow Lite files here, then rebuild:

  melspectrogram.tflite     (shared feature model)
  embedding_model.tflite    (shared feature model)
  tarx.tflite               (your trained "Tars" model: a model trained for another name will not hear it; any other *.tflite name also works.
                             For a first test you can use a pretrained one such as hey_jarvis_v0.1.tflite)

Get the shared models and the pretrained examples from the openWakeWord GitHub releases page
(github.com/dscripka/openWakeWord, Releases). Train "tars" (the way the name is said) with its automatic training notebook on Google Colab
(it makes synthetic speech with Piper TTS, so it needs no recordings), export the classifier as .tflite and drop it here.
Then: Settings > Wake word > Engine > openWakeWord (free) > switch on. The notification shows the live score.
