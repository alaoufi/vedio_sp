
## Voice isolation («عزل الصوت»)

Player menu → «عزل الصوت» keeps only the human voice of a clip and adds it to the
library as a new audio item named `<title> صوت`; the music is never saved and the
original clip is untouched.

- Model: **Kim_Vocal_2** (MDX-Net, ONNX, 67 MB), downloaded once on first use from
  Hugging Face mirrors and verified by SHA-256 (`audio/vocal/VocalModelStore.kt`);
  not bundled, so updates stay small. Credits: KimberleyJensen (free use granted,
  incl. commercial), MDX-Net by kuielab, distributed by Ultimate Vocal Remover
  (Anjok07, aufr33).
- `MdxSeparator` reproduces the reference UVR pipeline (n_fft 7680, hop 1024,
  3072 bins × 256 frames, edge trim, ×1.009); on a MUSDB excerpt it matches the
  Python reference exactly (SDR 8.16 dB). Local check:
  `MVL_VOX_TEST_DIR=<dir with Kim_Vocal_2.onnx, mixture.wav, vocals.wav> ./gradlew testDebugUnitTest`.
- `VocalIsolationWorker` runs in WorkManager and resumes from the last finished
  chunk if Android stops it. No database schema change.
- Native libs are compressed in the APK (`useLegacyPackaging`) and 32-bit x86 is
  excluded, which keeps the APK ~58 MB despite ONNX Runtime.
