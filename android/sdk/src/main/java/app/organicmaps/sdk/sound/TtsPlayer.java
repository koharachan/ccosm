package app.organicmaps.sdk.sound;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.res.Configuration;
import android.database.ContentObserver;
import android.media.AudioManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.text.TextUtils;
import android.util.Pair;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.core.os.ConfigurationCompat;
import androidx.core.os.LocaleListCompat;
import androidx.media.AudioAttributesCompat;
import androidx.media.AudioFocusRequestCompat;
import androidx.media.AudioManagerCompat;
import app.organicmaps.sdk.util.Config;
import app.organicmaps.sdk.util.log.Logger;
import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.json.JSONException;

/**
 * {@code TtsPlayer} pronounces navigation instructions.
 * <p>
 * The voice is one of system TTS engines, a {@link VoicePack}, a downloaded {@link VoiceModel} or a server with
 * an OpenAI compatible API ({@link VoiceApi}), see {@link #getVoices}.
 * <p>
 * If the user didn't choose a voice, then all system engines are checked for the wanted language, starting from the
 * default one. An engine may be absent, broken or may not know the language, it's usual for phones sold in China.
 * The built-in voice pack is used for Chinese in this case.
 * <p>
 * A failure never changes the user's settings, so the voice works again when the engine is fixed.
 */
public enum TtsPlayer
{
  INSTANCE;

  public record VoiceOption(@NonNull String id, @NonNull String title) {}

  public static final String VOICE_AUTO = "";
  public static final String VOICE_API = "openai";
  private static final String PREFIX_SYSTEM = "system:";
  private static final String PREFIX_PACK = "pack:";
  private static final String PREFIX_MODEL = "model:";

  private static final String TAG = TtsPlayer.class.getSimpleName();
  private static final float SPEECH_RATE = 1.0f;
  private static final int TTS_SPEAK_DELAY_MILLIS = 50;
  /// Some engines never report the result of initialization.
  private static final int ENGINE_TIMEOUT_MILLIS = 5000;
  private static final int UTTERANCE_TIMEOUT_SEC = 20;

  @Nullable
  private static List<Pair<String, String>> sSupportedLanguages = null;

  /// Is called when a voice becomes ready or unavailable after a change of the voice or the system engine.
  @Nullable
  public static Runnable sOnReloadCallback = null;

  private ContentObserver mTtsEngineObserver;
  /// The system engine: the main voice or the fallback for texts which are not recorded in the voice pack.
  @Nullable
  private TextToSpeech mTts;
  /// Is not null for all the voices except system ones.
  @Nullable
  private VoiceSpeaker mSpeaker;
  @Nullable
  private VoicePack mPack;
  @Nullable
  private LanguageData mLanguage;
  private boolean mReady;
  private boolean mInitializing;
  private boolean mPreviewWhenReady;
  private volatile boolean mSystemFallback;
  /// Callbacks from previous engines are ignored.
  private int mGeneration;

  private final AudioFocusRequestCompat mAudioFocusRequest =
      new AudioFocusRequestCompat.Builder(AudioManagerCompat.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
          .setAudioAttributes(new AudioAttributesCompat.Builder()
                                  .setUsage(AudioAttributesCompat.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                                  .setContentType(AudioAttributesCompat.CONTENT_TYPE_SPEECH)
                                  .build())
          .setOnAudioFocusChangeListener(focusChange -> {})
          .build();
  private AudioManager mAudioManager;

  private final Bundle mParams = new Bundle();
  private final Handler mHandler = new Handler(Looper.getMainLooper());
  private final Map<String, CountDownLatch> mUtterances = new ConcurrentHashMap<>();

  @SuppressWarnings("NotNullFieldNotInitialized")
  @NonNull
  private Context mContext;

  TtsPlayer() {}

  // Initialization.

  public void initialize(@NonNull Context context)
  {
    mContext = context.getApplicationContext();
    if (mReady || mInitializing)
      return;

    mAudioManager = ContextCompat.getSystemService(mContext, AudioManager.class);
    mParams.putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, Config.TTS.getVolume());
    nativeEnableDetailedNotifications(Config.TTS.getAnnounceDetails());

    if (mTtsEngineObserver == null)
    {
      mTtsEngineObserver = new ContentObserver(mHandler) {
        @Override
        public void onChange(boolean selfChange)
        {
          Logger.d(TAG, "System TTS engine changed – reloading TTS engine");
          reload();
        }
      };
      mContext.getContentResolver().registerContentObserver(Settings.Secure.getUriFor("tts_default_synth"), false,
                                                            mTtsEngineObserver);
    }
    reload();
  }

  /**
   * Should be called after changes of the voice, its files or parameters.
   */
  public void reload()
  {
    mGeneration++;
    releaseVoice();
    mInitializing = true;

    final String voice = Config.TTS.getVoice();
    if (voice.startsWith(PREFIX_SYSTEM))
    {
      final String engine = voice.substring(PREFIX_SYSTEM.length());
      startEngine(engine, () -> {
        if (chooseLanguage(true))
          onReady();
        else
          onVoiceFailed(voice);
      }, () -> onVoiceFailed(voice));
    }
    else if (voice.equals(VOICE_AUTO))
    {
      final List<String> engines = new ArrayList<>();
      engines.add(null); // The default one.
      for (VoiceOption engine : getSystemEngines())
        engines.add(engine.id.substring(PREFIX_SYSTEM.length()));
      tryEngines(engines, 0, null, false);
    }
    else if (startSpeaker(voice))
      onReady();
    else
      onVoiceFailed(voice);
  }

  /// The chosen voice is broken or was removed, but the user still needs instructions.
  private void onVoiceFailed(@NonNull String voice)
  {
    Logger.w(TAG, "Failed to use the voice " + voice);
    releaseVoice();
    if (isChinese(getWantedLanguage()) && startSpeaker(PREFIX_PACK + VoicePacks.BUILT_IN_ID))
      onReady();
    else
      onUnavailable();
  }

  /**
   * @param fallback an engine which works, but doesn't know the wanted language.
   */
  private void tryEngines(@NonNull List<String> engines, int index, @Nullable String fallback, boolean hasFallback)
  {
    if (index < engines.size())
    {
      final String engine = engines.get(index);
      startEngine(engine, () -> {
        if (chooseLanguage(false))
        {
          onReady();
          return;
        }
        final boolean usable = chooseLanguage(true);
        releaseVoice();
        if (usable && !hasFallback)
          tryEngines(engines, index + 1, engine, true);
        else
          tryEngines(engines, index + 1, fallback, hasFallback);
      }, () -> {
        releaseVoice();
        tryEngines(engines, index + 1, fallback, hasFallback);
      });
      return;
    }

    if (isChinese(getWantedLanguage()) && startSpeaker(PREFIX_PACK + VoicePacks.BUILT_IN_ID))
      onReady();
    else if (hasFallback)
      startEngine(fallback, () -> {
        if (chooseLanguage(true))
          onReady();
        else
          onUnavailable();
      }, this::onUnavailable);
    else
      onUnavailable();
  }

  private void startEngine(@Nullable String engine, @NonNull Runnable onSuccess, @NonNull Runnable onError)
  {
    final int generation = ++mGeneration;
    final Runnable timeout = () ->
    {
      if (generation != mGeneration)
        return;
      Logger.e(TAG, "TTS engine doesn't respond: " + engine);
      mGeneration++;
      onError.run();
    };
    // The listener can be called from a non-main thread or even from the constructor.
    // https://github.com/organicmaps/organicmaps/issues/6903
    mTts = new TextToSpeech(mContext,
                            status
                            -> mHandler.post(() -> {
                              if (generation != mGeneration)
                                return;
                              mHandler.removeCallbacks(timeout);
                              if (status != TextToSpeech.SUCCESS || mTts == null)
                              {
                                Logger.e(TAG, "Failed to initialize TTS engine: " + engine);
                                onError.run();
                                return;
                              }
                              try
                              {
                                mTts.setSpeechRate(SPEECH_RATE);
                                mTts.setAudioAttributes(AudioFocusManager.AUDIO_ATTRIBUTES);
                                mTts.setOnUtteranceProgressListener(mUtteranceListener);
                              }
                              catch (IllegalArgumentException e)
                              {
                                Logger.e(TAG, "TTS engine is corrupted: " + engine, e);
                                onError.run();
                                return;
                              }
                              onSuccess.run();
                            }),
                            engine);
    mHandler.postDelayed(timeout, ENGINE_TIMEOUT_MILLIS);
  }

  private boolean startSpeaker(@NonNull String voice)
  {
    try
    {
      VoicePack pack = null;
      SpeechSynthesizer synthesizer = null;
      if (voice.startsWith(PREFIX_PACK))
      {
        pack = VoicePacks.get(mContext, voice.substring(PREFIX_PACK.length()));
        if (pack == null)
          return false;
        synthesizer = createPackSynthesizer(pack);
      }
      else
      {
        // There are no recorded phrases, so all the texts are synthesized.
        pack = VoicePack.parse("{\"id\":\"none\"}");
        if (voice.equals(VOICE_API))
        {
          final VoiceApi api = VoiceApi.load(mContext);
          if (api.isConfigured())
            synthesizer = new OpenAiSynthesizer(api.url(), api.key(), api.model(), api.voice(), SPEECH_RATE);
        }
        else if (voice.startsWith(PREFIX_MODEL))
          synthesizer = createModelSynthesizer(voice.substring(PREFIX_MODEL.length()));
        if (synthesizer == null)
          return false;
      }

      mPack = pack;
      mSpeaker = new VoiceSpeaker(mContext, pack, synthesizer, mSpeakerListener);
      mSpeaker.setVolume(Config.TTS.getVolume());
      if (!chooseLanguage(true))
      {
        releaseVoice();
        return false;
      }
      if (voice.startsWith(PREFIX_PACK) && synthesizer == null)
        startSystemFallback();
      return true;
    }
    catch (JSONException e)
    {
      Logger.e(TAG, "Failed to create the voice " + voice, e);
      return false;
    }
  }

  /// Names of streets are not recorded, but a system engine may say them.
  private void startSystemFallback()
  {
    startEngine(null, () -> {
      try
      {
        if (mTts != null && mLanguage != null && mTts.setLanguage(mLanguage.locale) >= TextToSpeech.LANG_AVAILABLE)
          mSystemFallback = true;
      }
      catch (IllegalArgumentException e)
      {
        Logger.e(TAG, "TTS engine is corrupted", e);
      }
    }, () -> {});
  }

  @Nullable
  private SpeechSynthesizer createModelSynthesizer(@NonNull String id)
  {
    for (VoiceModel model : VoiceModel.values())
      if (model.id.equals(id) && model.isDownloaded(mContext))
        return new SherpaSynthesizer(model.getDirectory(mContext), model.speaker, SPEECH_RATE);
    return null;
  }

  @Nullable
  private SpeechSynthesizer createPackSynthesizer(@NonNull VoicePack pack)
  {
    final double speed = pack.engine.optDouble("speed", SPEECH_RATE);
    if (pack.engineType.equals("openai"))
    {
      final VoiceApi api = VoiceApi.load(mContext);
      final String url = pack.engine.optString("url", api.url());
      // The user's key is a secret, it should not be sent to a server chosen by an author of the voice pack.
      final String key = url.equals(api.url()) ? api.key() : "";
      if (VoiceApi.isCorrectUrl(url))
        return new OpenAiSynthesizer(url, key, pack.engine.optString("model", api.model()),
                                     pack.engine.optString("voice", api.voice()), speed);
    }
    else if (pack.engineType.equals("sherpa") && pack.directory != null)
    {
      final String directory = pack.engine.optString("directory", "model");
      if (!directory.contains(".."))
        return new SherpaSynthesizer(new File(pack.directory, directory), pack.engine.optInt("speaker"), (float) speed);
    }

    // Downloaded models can say everything what isn't recorded. The second one sounds like the built-in pack.
    final SpeechSynthesizer kokoro = createModelSynthesizer(VoiceModel.KOKORO.id);
    return kokoro != null ? kokoro : createModelSynthesizer(VoiceModel.MELO.id);
  }

  private void releaseVoice()
  {
    mReady = false;
    mSystemFallback = false;
    mPack = null;
    mLanguage = null;
    mUtterances.values().forEach(CountDownLatch::countDown);
    mUtterances.clear();
    if (mSpeaker != null)
      mSpeaker.release();
    mSpeaker = null;
    if (mTts != null)
      mTts.shutdown();
    mTts = null;
    abandonAudioFocus();
  }

  private void onReady()
  {
    mReady = true;
    mInitializing = false;
    nativeEnableTurnNotifications(Config.TTS.isEnabled());
    if (mPreviewWhenReady)
      preview();
    mPreviewWhenReady = false;
    if (sOnReloadCallback != null)
      sOnReloadCallback.run();
  }

  private void onUnavailable()
  {
    Logger.w(TAG, "There are no voices for " + getWantedLanguage());
    releaseVoice();
    mInitializing = false;
    mPreviewWhenReady = false;
    nativeEnableTurnNotifications(false);
    if (sOnReloadCallback != null)
      sOnReloadCallback.run();
  }

  // Voices.

  /**
   * @return titles are empty for {@link #VOICE_AUTO} and {@link #VOICE_API}, they should be translated.
   */
  @NonNull
  public List<VoiceOption> getVoices()
  {
    final List<VoiceOption> res = new ArrayList<>();
    res.add(new VoiceOption(VOICE_AUTO, ""));
    for (VoicePack pack : VoicePacks.getAll(mContext))
      res.add(new VoiceOption(PREFIX_PACK + pack.id, pack.name));
    res.addAll(getSystemEngines());
    for (VoiceModel model : VoiceModel.values())
      if (model.isDownloaded(mContext))
        res.add(new VoiceOption(PREFIX_MODEL + model.id, model.title));
    if (VoiceApi.load(mContext).isConfigured())
      res.add(new VoiceOption(VOICE_API, ""));
    return res;
  }

  @NonNull
  private List<VoiceOption> getSystemEngines()
  {
    final List<VoiceOption> res = new ArrayList<>();
    final PackageManager pm = mContext.getPackageManager();
    for (ResolveInfo info : pm.queryIntentServices(new Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE), 0))
      if (info.serviceInfo != null)
        res.add(new VoiceOption(PREFIX_SYSTEM + info.serviceInfo.packageName, info.loadLabel(pm).toString()));
    return res;
  }

  /**
   * Switches the voice and introduces it.
   */
  public void setVoice(@NonNull String id)
  {
    Config.TTS.setVoice(id);
    mPreviewWhenReady = true;
    reload();
  }

  @NonNull
  public static String getPackVoiceId(@NonNull VoicePack pack)
  {
    return PREFIX_PACK + pack.id;
  }

  @Nullable
  public VoicePack getVoicePack()
  {
    return mPack;
  }

  /// @return true if instructions can't be pronounced in the wanted language.
  public boolean isLanguageMissing()
  {
    if (mInitializing)
      return false;
    final String wanted = getWantedLanguage();
    return !mReady || mLanguage == null
 || !(mLanguage.matchesInternalCode(wanted) || (isChinese(wanted) && isChinese(mLanguage.internalCode)));
  }

  /// @return true if the voice in use isn't the one chosen by the user.
  public boolean isVoiceReplaced()
  {
    final String voice = Config.TTS.getVoice();
    if (!mReady || voice.equals(VOICE_AUTO))
      return false;
    return voice.startsWith(PREFIX_SYSTEM) ? mSpeaker != null
                                           : mPack != null && !voice.equals(getPackVoiceId(mPack)) && mPack.isBuiltIn();
  }

  // Languages.

  @NonNull
  private static String getInternalCode(@NonNull String language)
  {
    return new LanguageData(language, "").internalCode;
  }

  private static boolean isChinese(@NonNull String internalCode)
  {
    return internalCode.startsWith("zh");
  }

  /**
   * @return the language chosen by the user or the first supported language of the system.
   */
  @NonNull
  private String getWantedLanguage()
  {
    final String selected = Config.TTS.getLanguage();
    if (!TextUtils.isEmpty(selected))
      return selected;

    final Configuration config = mContext.getResources().getConfiguration();
    final LocaleListCompat locales = ConfigurationCompat.getLocales(config);
    for (int i = 0; i < locales.size(); i++)
    {
      final Locale locale = locales.get(i);
      if (locale == null)
        continue;
      if (locale.getLanguage().equals("zh"))
      {
        final boolean traditional = locale.getScript().equals("Hant")
                                 || (locale.getScript().isEmpty() && locale.getCountry().matches("TW|HK|MO"));
        return traditional ? "zh-Hant" : "zh-Hans";
      }
      for (Pair<String, String> language : getSupportedLanguages())
      {
        final LanguageData data = new LanguageData(language.first, language.second);
        if (data.locale.getLanguage().equals(locale.getLanguage()))
          return data.internalCode;
      }
    }
    return "en";
  }

  /**
   * @param allowOther uses another language if the wanted one isn't available.
   */
  private boolean chooseLanguage(boolean allowOther)
  {
    final List<LanguageData> languages = getUsableLanguages();
    final String wanted = getWantedLanguage();
    final LanguageData found = findLanguage(wanted, languages);
    if (found != null && applyLanguage(found))
      return true;
    // Another script doesn't matter for pronunciation.
    if (isChinese(wanted))
    {
      for (LanguageData language : languages)
        if (isChinese(language.internalCode) && language.downloaded && applyLanguage(language))
          return true;
    }
    if (!allowOther)
      return false;
    final LanguageData english = findLanguage("en", languages);
    if (english != null && applyLanguage(english))
      return true;
    for (LanguageData language : languages)
      if (language.downloaded && applyLanguage(language))
        return true;
    return false;
  }

  @Nullable
  private static LanguageData findLanguage(@NonNull String internalCode, @NonNull List<LanguageData> languages)
  {
    for (LanguageData language : languages)
      if (language.downloaded && language.matchesInternalCode(internalCode))
        return language;
    return null;
  }

  private boolean applyLanguage(@NonNull LanguageData language)
  {
    try
    {
      if (mSpeaker == null && (mTts == null || mTts.setLanguage(language.locale) < TextToSpeech.LANG_AVAILABLE))
        return false;
      nativeSetTurnNotificationsLocale(language.internalCode);
      mLanguage = language;
      return true;
    }
    catch (IllegalArgumentException e)
    {
      Logger.e(TAG, "Failed to set the language", e);
      return false;
    }
  }

  @NonNull
  private List<LanguageData> getUsableLanguages()
  {
    final List<LanguageData> res = new ArrayList<>();
    for (final Pair<String, String> language : getSupportedLanguages())
    {
      if (mSpeaker != null)
      {
        if (isSpokenByVoice(getInternalCode(language.first)))
          res.add(new LanguageData(language.first, language.second));
        continue;
      }
      try
      {
        if (mTts != null)
          res.add(new LanguageData(language.first, language.second, mTts));
      }
      catch (LanguageData.NotAvailableException ex)
      {
        Logger.w(TAG, "Failed to get usable languages " + ex.getMessage());
      }
      catch (IllegalArgumentException e)
      {
        Logger.e(TAG, "Failed to get usable languages", e);
        return Collections.emptyList();
      }
    }
    return res;
  }

  private boolean isSpokenByVoice(@NonNull String internalCode)
  {
    final String voice = Config.TTS.getVoice();
    if (mPack != null && !mPack.id.equals("none"))
      return internalCode.equals(mPack.language) || (isChinese(internalCode) && isChinese(mPack.language));
    if (voice.startsWith(PREFIX_MODEL))
      return isChinese(internalCode) || internalCode.equals("en");
    return true;
  }

  /**
   * Checks languages again, because their data could be downloaded.
   */
  @NonNull
  public List<LanguageData> refreshLanguages()
  {
    if (!mReady)
      return Collections.emptyList();
    chooseLanguage(true);
    return getUsableLanguages();
  }

  @Nullable
  public LanguageData getLanguage()
  {
    return mReady ? mLanguage : null;
  }

  public void setLanguage(@NonNull LanguageData language)
  {
    Config.TTS.setLanguage(language.internalCode);
    if (mReady && !applyLanguage(language))
      reload();
  }

  @Nullable
  public String getLanguageDisplayName()
  {
    final LanguageData language = getLanguage();
    return language != null ? language.locale.getDisplayName(language.locale) : null;
  }

  @NonNull
  private static List<Pair<String, String>> getSupportedLanguages()
  {
    if (sSupportedLanguages == null)
      sSupportedLanguages = nativeGetSupportedLanguages();
    return sSupportedLanguages;
  }

  // Speech.

  public static boolean isReady()
  {
    return INSTANCE.mReady;
  }

  public static boolean isEnabled()
  {
    return (isReady() && nativeAreTurnNotificationsEnabled());
  }

  public static void setEnabled(boolean enabled)
  {
    Config.TTS.setEnabled(enabled);
    nativeEnableTurnNotifications(enabled && isReady());
    if (!enabled)
      INSTANCE.stop();
  }

  public static void setAnnounceDetails(boolean enabled)
  {
    Config.TTS.setAnnounceDetails(enabled);
    nativeEnableDetailedNotifications(enabled);
  }

  public float getVolume()
  {
    return Config.TTS.getVolume();
  }

  public void setVolume(final float volume)
  {
    mParams.putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, volume);
    if (mSpeaker != null)
      mSpeaker.setVolume(volume);
    Config.TTS.setVolume(volume);
  }

  /**
   * Says an introduction of the voice or an example of an instruction.
   */
  public void preview()
  {
    if (mLanguage == null)
      return;
    final String line = mPack == null ? null : mPack.getLine(VoicePack.Event.SELECT);
    speakInternal(line != null ? line : getPhrase("in_500_meters") + " " + getPhrase("make_a_right_turn"));
  }

  public void playStart()
  {
    final String line = mPack == null ? null : mPack.getLine(VoicePack.Event.START);
    if (line != null)
      speak(line);
  }

  public void speak(@NonNull String textToSpeak)
  {
    if (Config.TTS.isEnabled())
      speakInternal(textToSpeak);
  }

  private void speakInternal(@NonNull String text)
  {
    if (!mReady)
      return;
    if (mSpeaker != null)
    {
      mSpeaker.speak(text);
      return;
    }

    final boolean isMusicActive = mAudioManager.isMusicActive();
    AudioManagerCompat.requestAudioFocus(mAudioManager, mAudioFocusRequest);
    final long delay = isMusicActive ? TTS_SPEAK_DELAY_MILLIS : 0;
    final int generation = mGeneration;
    mHandler.postDelayed(() -> {
      if (generation == mGeneration && !speakBySystem(text))
      {
        abandonAudioFocus();
        reload();
      }
    }, delay);
  }

  private boolean speakBySystem(@NonNull String text)
  {
    try
    {
      return mTts != null && mTts.speak(text, TextToSpeech.QUEUE_ADD, mParams, text) == TextToSpeech.SUCCESS;
    }
    catch (IllegalArgumentException e)
    {
      Logger.e(TAG, "Failed to speak", e);
      return false;
    }
  }

  public void playTurnNotifications(@NonNull String[] turnNotifications)
  {
    for (String text : turnNotifications)
      speak(replaceByLine(text));
  }

  /// Uses own phrases of the voice pack for events.
  @NonNull
  private String replaceByLine(@NonNull String text)
  {
    if (mPack == null)
      return text;
    VoicePack.Event event = null;
    if (isPhrase(text, "you_have_reached_the_destination"))
      event = VoicePack.Event.ARRIVE;
    else if (isPhrase(text, "route_recalculating"))
      event = VoicePack.Event.RECALCULATE;
    final String line = event == null ? null : mPack.getLine(event);
    return line == null ? text : line;
  }

  private static boolean isPhrase(@NonNull String text, @NonNull String id)
  {
    return VoicePack.normalize(text).equals(VoicePack.normalize(nativeGetPhrase(id)));
  }

  @NonNull
  private static String getPhrase(@NonNull String id)
  {
    return nativeGetPhrase(id);
  }

  public void stop()
  {
    if (!mReady)
      return;
    if (mSpeaker != null)
      mSpeaker.stop();
    mUtterances.values().forEach(CountDownLatch::countDown);
    try
    {
      if (mTts != null)
        mTts.stop();
    }
    catch (IllegalArgumentException e)
    {
      Logger.e(TAG, "Failed to stop", e);
    }
    abandonAudioFocus();
  }

  private void abandonAudioFocus()
  {
    if (mAudioManager != null)
      AudioManagerCompat.abandonAudioFocusRequest(mAudioManager, mAudioFocusRequest);
  }

  private final UtteranceProgressListener mUtteranceListener = new UtteranceProgressListener() {
    @Override
    public void onStart(String utteranceId)
    {
      AudioManagerCompat.requestAudioFocus(mAudioManager, mAudioFocusRequest);
    }

    @Override
    public void onDone(String utteranceId)
    {
      final CountDownLatch latch = mUtterances.remove(utteranceId);
      if (latch != null)
        latch.countDown();
      else
        abandonAudioFocus();
    }

    @Override
    @SuppressWarnings("deprecated") // abstract method must be implemented
    public void onError(String utteranceId)
    {
      onDone(utteranceId);
    }

    @Override
    public void onError(String utteranceId, int errorCode)
    {
      onDone(utteranceId);
    }
  };

  private final VoiceSpeaker.Listener mSpeakerListener = new VoiceSpeaker.Listener() {
    @Override
    public void onStart()
    {
      AudioManagerCompat.requestAudioFocus(mAudioManager, mAudioFocusRequest);
    }

    @Override
    public void onDone()
    {
      abandonAudioFocus();
    }

    @Override
    public boolean onNotSupported(@NonNull String text)
    {
      if (!mSystemFallback)
        return false;
      final CountDownLatch latch = new CountDownLatch(1);
      mUtterances.put(text, latch);
      mHandler.post(() -> {
        if (!speakBySystem(text))
          latch.countDown();
      });
      try
      {
        // The next phrase should wait for the end of this one.
        // noinspection ResultOfMethodCallIgnored
        latch.await(UTTERANCE_TIMEOUT_SEC, TimeUnit.SECONDS);
      }
      catch (InterruptedException e)
      {
        Thread.currentThread().interrupt();
      }
      return true;
    }
  };

  private native static void nativeEnableTurnNotifications(boolean enable);
  private native static void nativeEnableDetailedNotifications(boolean enable);
  private native static boolean nativeAreTurnNotificationsEnabled();
  private native static void nativeSetTurnNotificationsLocale(String code);
  private native static String nativeGetTurnNotificationsLocale();
  /// @return a text from sound-strings in the current language.
  @NonNull
  private native static String nativeGetPhrase(@NonNull String id);
  @NonNull
  private native static List<Pair<String, String>> nativeGetSupportedLanguages();
}
