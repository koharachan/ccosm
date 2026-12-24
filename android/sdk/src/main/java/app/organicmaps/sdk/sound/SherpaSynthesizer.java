package app.organicmaps.sdk.sound;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import com.k2fsa.sherpa.onnx.GeneratedAudio;
import com.k2fsa.sherpa.onnx.OfflineTts;
import com.k2fsa.sherpa.onnx.OfflineTtsConfig;
import com.k2fsa.sherpa.onnx.OfflineTtsKokoroModelConfig;
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig;
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig;
import java.io.File;
import java.io.IOException;
import java.util.Arrays;

/**
 * Runs a VITS (MeloTTS) or Kokoro model on the device by sherpa-onnx.
 */
final class SherpaSynthesizer implements SpeechSynthesizer
{
  private final File mDirectory;
  private final int mSpeaker;
  private final float mSpeed;
  @Nullable
  private OfflineTts mTts;

  /**
   * @param directory with model.onnx, tokens.txt, lexicon*.txt, optional *.fst rules and voices.bin for Kokoro.
   */
  SherpaSynthesizer(@NonNull File directory, int speaker, float speed)
  {
    mDirectory = directory;
    mSpeaker = speaker;
    mSpeed = speed;
  }

  @NonNull
  @Override
  public String getKey()
  {
    return "sherpa|" + mDirectory + "|" + mSpeaker + "|" + mSpeed;
  }

  @Override
  public void synthesize(@NonNull String text, @NonNull File output) throws IOException
  {
    try
    {
      if (mTts == null)
        mTts = new OfflineTts(null, createConfig());
      final GeneratedAudio audio = mTts.generate(text, mSpeaker, mSpeed);
      if (audio.getSamples().length == 0 || !audio.save(output.getAbsolutePath()))
        throw new IOException("Failed to synthesize the speech");
    }
    catch (RuntimeException | LinkageError e)
    {
      throw new IOException(e);
    }
  }

  @Override
  public void release()
  {
    if (mTts != null)
      mTts.free();
    mTts = null;
  }

  @NonNull
  private OfflineTtsConfig createConfig() throws IOException
  {
    // The native code terminates the application if there are no files.
    final String model = require("model.onnx");
    final String tokens = require("tokens.txt");
    final String lexicon = list("lexicon", ".txt");

    final OfflineTtsModelConfig modelConfig = new OfflineTtsModelConfig();
    if (new File(mDirectory, "voices.bin").isFile())
    {
      final OfflineTtsKokoroModelConfig kokoro = new OfflineTtsKokoroModelConfig();
      kokoro.setModel(model);
      kokoro.setTokens(tokens);
      kokoro.setLexicon(lexicon);
      kokoro.setVoices(require("voices.bin"));
      modelConfig.setKokoro(kokoro);
    }
    else
    {
      final OfflineTtsVitsModelConfig vits = new OfflineTtsVitsModelConfig();
      vits.setModel(model);
      vits.setTokens(tokens);
      vits.setLexicon(lexicon);
      modelConfig.setVits(vits);
    }
    modelConfig.setNumThreads(Math.max(1, Math.min(4, Runtime.getRuntime().availableProcessors() / 2)));

    final OfflineTtsConfig config = new OfflineTtsConfig();
    config.setModel(modelConfig);
    config.setRuleFsts(list("", ".fst"));
    return config;
  }

  @NonNull
  private String require(@NonNull String name) throws IOException
  {
    final File file = new File(mDirectory, name);
    if (!file.isFile() || file.length() == 0)
      throw new IOException("There is no " + file);
    return file.getAbsolutePath();
  }

  @NonNull
  private String list(@NonNull String prefix, @NonNull String suffix)
  {
    final File[] files = mDirectory.listFiles((dir, name) -> name.startsWith(prefix) && name.endsWith(suffix));
    if (files == null)
      return "";
    Arrays.sort(files);
    final StringBuilder sb = new StringBuilder();
    for (File file : files)
      sb.append(sb.length() == 0 ? "" : ",").append(file.getAbsolutePath());
    return sb.toString();
  }
}
