package app.organicmaps.sdk.sound;

import android.text.TextUtils;
import androidx.annotation.NonNull;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Uses any server with an OpenAI compatible /audio/speech endpoint.
 */
final class OpenAiSynthesizer implements SpeechSynthesizer
{
  // The phrase is useless if it comes too late.
  private static final int TIMEOUT_MS = 6000;

  private final String mUrl;
  private final String mApiKey;
  private final String mModel;
  private final String mVoice;
  private final double mSpeed;

  OpenAiSynthesizer(@NonNull String url, @NonNull String apiKey, @NonNull String model, @NonNull String voice,
                    double speed)
  {
    mUrl = url.replaceAll("/+$", "") + "/audio/speech";
    mApiKey = apiKey;
    mModel = model;
    mVoice = voice;
    mSpeed = speed;
  }

  @NonNull
  @Override
  public String getKey()
  {
    return "openai|" + mUrl + "|" + mModel + "|" + mVoice + "|" + mSpeed;
  }

  @Override
  public void synthesize(@NonNull String text, @NonNull File output) throws IOException
  {
    final byte[] body;
    try
    {
      body = new JSONObject()
                 .put("model", mModel)
                 .put("voice", mVoice)
                 .put("input", text)
                 .put("speed", mSpeed)
                 .put("response_format", "mp3")
                 .toString()
                 .getBytes(StandardCharsets.UTF_8);
    }
    catch (JSONException e)
    {
      throw new IOException(e);
    }

    final HttpURLConnection connection = (HttpURLConnection) new URL(mUrl).openConnection();
    try
    {
      connection.setConnectTimeout(TIMEOUT_MS);
      connection.setReadTimeout(TIMEOUT_MS);
      connection.setRequestMethod("POST");
      connection.setDoOutput(true);
      connection.setFixedLengthStreamingMode(body.length);
      connection.setRequestProperty("Content-Type", "application/json");
      if (!TextUtils.isEmpty(mApiKey))
        connection.setRequestProperty("Authorization", "Bearer " + mApiKey);
      try (OutputStream os = connection.getOutputStream())
      {
        os.write(body);
      }
      if (connection.getResponseCode() != HttpURLConnection.HTTP_OK)
        throw new IOException("HTTP " + connection.getResponseCode());
      try (InputStream is = connection.getInputStream(); OutputStream os = new FileOutputStream(output))
      {
        final byte[] buffer = new byte[16 * 1024];
        for (int size = is.read(buffer); size >= 0; size = is.read(buffer))
          os.write(buffer, 0, size);
      }
    }
    finally
    {
      connection.disconnect();
    }
  }
}
