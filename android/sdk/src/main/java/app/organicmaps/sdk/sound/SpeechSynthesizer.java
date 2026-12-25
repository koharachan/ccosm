package app.organicmaps.sdk.sound;

import androidx.annotation.NonNull;
import androidx.annotation.WorkerThread;
import java.io.File;
import java.io.IOException;

/**
 * Makes an audio file from a text.
 */
interface SpeechSynthesizer
{
  /// Identifies the voice, is used for caching of audio files.
  @NonNull
  String getKey();

  @WorkerThread
  void synthesize(@NonNull String text, @NonNull File output) throws IOException;

  @WorkerThread
  default void release()
  {}
}
