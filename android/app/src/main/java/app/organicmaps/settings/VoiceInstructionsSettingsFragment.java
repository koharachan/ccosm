package app.organicmaps.settings;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ContentResolver;
import android.content.Intent;
import android.os.Bundle;
import android.speech.tts.TextToSpeech;
import android.text.InputType;
import android.text.Spannable;
import android.text.SpannableString;
import android.text.format.Formatter;
import android.text.style.ForegroundColorSpan;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Toast;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.StringRes;
import androidx.core.content.ContextCompat;
import androidx.preference.ListPreference;
import androidx.preference.Preference;
import androidx.preference.SeekBarPreference;
import androidx.preference.TwoStatePreference;
import app.organicmaps.R;
import app.organicmaps.sdk.Framework;
import app.organicmaps.sdk.settings.SpeedCameraMode;
import app.organicmaps.sdk.sound.LanguageData;
import app.organicmaps.sdk.sound.TtsPlayer;
import app.organicmaps.sdk.sound.VoiceApi;
import app.organicmaps.sdk.sound.VoiceModel;
import app.organicmaps.sdk.sound.VoicePack;
import app.organicmaps.sdk.sound.VoicePacks;
import app.organicmaps.sdk.util.Config;
import app.organicmaps.util.UiUtils;
import app.organicmaps.util.Utils;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.textfield.TextInputEditText;
import com.google.android.material.textfield.TextInputLayout;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class VoiceInstructionsSettingsFragment extends BaseXmlSettingsFragment
{
  @NonNull
  @SuppressWarnings("NotNullFieldNotInitialized")
  private TwoStatePreference mTtsPrefEnabled;
  @NonNull
  @SuppressWarnings("NotNullFieldNotInitialized")
  private ListPreference mTtsPrefLanguages;
  @NonNull
  @SuppressWarnings("NotNullFieldNotInitialized")
  private SeekBarPreference mTtsVolume;
  @NonNull
  @SuppressWarnings("NotNullFieldNotInitialized")
  private TwoStatePreference mTtsPrefStreetNames;
  @NonNull
  @SuppressWarnings("NotNullFieldNotInitialized")
  private Preference mTtsLangInfo;
  @NonNull
  @SuppressWarnings("NotNullFieldNotInitialized")
  private Preference mTtsVoiceTest;

  @NonNull
  @SuppressWarnings("NotNullFieldNotInitialized")
  private ListPreference mVoice;
  @NonNull
  @SuppressWarnings("NotNullFieldNotInitialized")
  private Preference mGuide;
  @NonNull
  @SuppressWarnings("NotNullFieldNotInitialized")
  private TwoStatePreference mDetails;
  @NonNull
  @SuppressWarnings("NotNullFieldNotInitialized")
  private Preference mModel;
  @NonNull
  @SuppressWarnings("NotNullFieldNotInitialized")
  private Preference mRemove;

  @NonNull
  private final Map<String, LanguageData> mLanguages = new HashMap<>();
  private String mSelectedLanguage;

  private final ActivityResultLauncher<Intent> startInstallDataIntentForResult =
      registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), activityResult -> {
        if (activityResult.getResultCode() == Activity.RESULT_OK)
        {
          onInstallDataResult();
        }
      });

  private final ActivityResultLauncher<String[]> mPackPicker =
      registerForActivityResult(new ActivityResultContracts.OpenDocument(), uri -> {
        if (uri == null)
          return;
        final ContentResolver resolver = requireContext().getApplicationContext().getContentResolver();
        VoiceDownloads.importPack(requireContext(), () -> resolver.openInputStream(uri));
      });

  private final VoiceDownloads.Listener mDownloadsListener = new VoiceDownloads.Listener() {
    @Override
    public void onProgress(@NonNull VoiceModel model, int percent)
    {
      updateModelSummary();
    }

    @Override
    public void onModelFinished(@NonNull VoiceModel model, boolean success, boolean cancelled)
    {
      // Recorded phrases use the model for names of streets.
      if (success)
        TtsPlayer.INSTANCE.reload();
      else if (!cancelled)
        showToast(R.string.voice_download_failed);
      updateTts();
    }

    @Override
    public void onPackImported(@Nullable VoicePack pack)
    {
      if (pack == null)
        showToast(R.string.voice_import_failed);
      else
        TtsPlayer.INSTANCE.setVoice(TtsPlayer.getPackVoiceId(pack));
      updateTts();
    }
  };

  private final Preference.OnPreferenceChangeListener mEnabledListener = (preference, newValue) ->
  {
    TtsPlayer.setEnabled((Boolean) newValue);
    updateTts();
    return true;
  };

  private final Preference.OnPreferenceChangeListener mLangListener = (preference, newValue) ->
  {
    if (newValue == null)
      return false;

    mSelectedLanguage = (String) newValue;
    final LanguageData lang = mLanguages.get(mSelectedLanguage);
    if (lang == null)
      return false;

    if (lang.downloaded)
      setLanguage(lang);
    else
      UiUtils.startActivityForResult(startInstallDataIntentForResult,
                                     new Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA));

    return false;
  };

  private final Preference.OnPreferenceChangeListener mStreetNameListener = (preference, newValue) ->
  {
    boolean set = (Boolean) newValue;
    Config.TTS.setAnnounceStreets(set);

    return true;
  };

  @Override
  protected int getXmlResources()
  {
    return R.xml.prefs_voice_instructions;
  }

  @Override
  public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState)
  {
    super.onViewCreated(view, savedInstanceState);

    mTtsPrefEnabled = getPreference(getString(R.string.pref_tts_enabled));
    mTtsPrefLanguages = getPreference(getString(R.string.pref_tts_language));
    mTtsPrefStreetNames = findPreference(getString(R.string.pref_tts_street_names));
    mTtsLangInfo = getPreference(getString(R.string.pref_tts_info));

    getPreference(getString(R.string.pref_tts_open_system_settings))
        .setOnPreferenceClickListener(pref -> openSystemSettings());
    mGuide = getPreference(getString(R.string.pref_tts_guide));
    mGuide.setOnPreferenceClickListener(pref -> openSystemSettings());

    mTtsVoiceTest = getPreference(getString(R.string.pref_tts_test_voice));
    mTtsVoiceTest.setOnPreferenceClickListener(pref -> {
      Utils.showSnackbar(view, getString(R.string.pref_tts_playing_test_voice));
      TtsPlayer.INSTANCE.preview();
      return true;
    });
    initVoices();

    TtsPlayer.sOnReloadCallback = this::updateTts;
    VoiceDownloads.setListener(mDownloadsListener);

    initVolume();
    initTtsLangInfoLink();
    initSpeedCamerasPrefs();
    updateTts();
  }

  @Override
  public void onResume()
  {
    super.onResume();

    updateTts();
  }

  @Override
  public void onDestroyView()
  {
    TtsPlayer.sOnReloadCallback = null;
    VoiceDownloads.setListener(null);
    super.onDestroyView();
  }

  private void onInstallDataResult()
  {
    updateTts();

    LanguageData lang = mLanguages.get(mSelectedLanguage);
    if (lang != null && lang.downloaded)
      setLanguage(lang);
  }

  private void enableListeners(boolean enable)
  {
    mTtsPrefEnabled.setOnPreferenceChangeListener(enable ? mEnabledListener : null);
    mTtsPrefLanguages.setOnPreferenceChangeListener(enable ? mLangListener : null);
    mTtsPrefStreetNames.setOnPreferenceChangeListener(enable ? mStreetNameListener : null);
  }

  private void setLanguage(@NonNull LanguageData lang)
  {
    TtsPlayer.INSTANCE.setLanguage(lang);
    updateTts();
  }

  private boolean openSystemSettings()
  {
    try
    {
      startActivity(new Intent("com.android.settings.TTS_SETTINGS").setFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
      return true;
    }
    catch (ActivityNotFoundException e)
    {
      showToast(R.string.pref_tts_no_system_tts);
      return false;
    }
  }

  private void showToast(@StringRes int text)
  {
    Toast.makeText(requireContext(), text, Toast.LENGTH_LONG).show();
  }

  private void initVoices()
  {
    mVoice = getPreference(getString(R.string.pref_tts_voice));
    mVoice.setOnPreferenceChangeListener((preference, newValue) -> {
      TtsPlayer.INSTANCE.setVoice((String) newValue);
      updateTts();
      return true;
    });

    mDetails = getPreference(getString(R.string.pref_tts_details));
    mDetails.setChecked(Config.TTS.getAnnounceDetails());
    mDetails.setOnPreferenceChangeListener((preference, newValue) -> {
      TtsPlayer.setAnnounceDetails((Boolean) newValue);
      return true;
    });

    mModel = getPreference(getString(R.string.pref_tts_model));
    mModel.setOnPreferenceClickListener(preference -> {
      if (VoiceDownloads.getCurrentModel() != null)
        VoiceDownloads.cancel();
      else
        showModels();
      return true;
    });

    getPreference(getString(R.string.pref_tts_import)).setOnPreferenceClickListener(preference -> {
      final CharSequence[] items = {getString(R.string.voice_import_file), getString(R.string.voice_import_url)};
      new MaterialAlertDialogBuilder(requireContext())
          .setTitle(R.string.voice_import_title)
          .setItems(items,
                    (dialog, which) -> {
                      if (which == 0)
                        mPackPicker.launch(new String[] {"application/zip", "application/octet-stream"});
                      else
                        showImportUrl();
                    })
          .show();
      return true;
    });

    mRemove = getPreference(getString(R.string.pref_tts_remove));
    mRemove.setOnPreferenceClickListener(preference -> {
      final VoicePack pack = TtsPlayer.INSTANCE.getVoicePack();
      if (pack == null || pack.isBuiltIn())
        return true;
      new MaterialAlertDialogBuilder(requireContext())
          .setTitle(R.string.voice_remove_title)
          .setMessage(pack.name)
          .setNegativeButton(R.string.cancel, null)
          .setPositiveButton(R.string.delete,
                             (dialog, which) -> {
                               VoicePacks.remove(requireContext(), pack);
                               TtsPlayer.INSTANCE.setVoice(TtsPlayer.VOICE_AUTO);
                               updateTts();
                             })
          .show();
      return true;
    });

    getPreference(getString(R.string.pref_tts_api)).setOnPreferenceClickListener(preference -> {
      showApiSettings();
      return true;
    });
  }

  private void showModels()
  {
    final VoiceModel[] models = VoiceModel.values();
    final CharSequence[] items = new CharSequence[models.length];
    for (int i = 0; i < models.length; i++)
      items[i] = models[i].isDownloaded(requireContext())
                   ? getString(R.string.voice_model_delete, models[i].title)
                   : getString(R.string.voice_model_download, models[i].title,
                               Formatter.formatShortFileSize(requireContext(), models[i].getSize()));
    new MaterialAlertDialogBuilder(requireContext())
        .setTitle(R.string.voice_model_title)
        .setItems(items,
                  (dialog, which) -> {
                    final VoiceModel model = models[which];
                    if (model.isDownloaded(requireContext()))
                    {
                      model.delete(requireContext());
                      TtsPlayer.INSTANCE.reload();
                    }
                    else
                      VoiceDownloads.download(requireContext(), model);
                    updateTts();
                  })
        .show();
  }

  private void updateModelSummary()
  {
    final VoiceModel model = VoiceDownloads.getCurrentModel();
    mModel.setSummary(model == null
                          ? getString(R.string.voice_model_summary)
                          : getString(R.string.voice_model_downloading, model.title, VoiceDownloads.getPercent()));
  }

  @NonNull
  private EditText addInput(@NonNull LinearLayout layout, @StringRes int hint, @NonNull String text, int inputType)
  {
    final TextInputLayout input = new TextInputLayout(requireContext());
    final TextInputEditText edit = new TextInputEditText(input.getContext());
    edit.setInputType(InputType.TYPE_CLASS_TEXT | inputType);
    edit.setText(text);
    input.setHint(getString(hint));
    input.addView(edit);
    layout.addView(input);
    return edit;
  }

  @NonNull
  private LinearLayout createForm()
  {
    final LinearLayout layout = new LinearLayout(requireContext());
    layout.setOrientation(LinearLayout.VERTICAL);
    final int margin = getResources().getDimensionPixelSize(R.dimen.margin_base);
    layout.setPadding(margin, margin, margin, 0);
    return layout;
  }

  private void showImportUrl()
  {
    final LinearLayout form = createForm();
    final EditText url = addInput(form, R.string.voice_import_url, "https://", InputType.TYPE_TEXT_VARIATION_URI);
    new MaterialAlertDialogBuilder(requireContext())
        .setTitle(R.string.voice_import_title)
        .setView(form)
        .setNegativeButton(R.string.cancel, null)
        .setPositiveButton(R.string.download,
                           (dialog, which) -> {
                             final String text = url.getText().toString().trim();
                             if (VoiceApi.isCorrectUrl(text))
                               VoiceDownloads.importPack(requireContext(), () -> VoiceDownloads.openUrl(text));
                             else
                               showToast(R.string.voice_api_wrong_url);
                           })
        .show();
  }

  private void showApiSettings()
  {
    final VoiceApi api = VoiceApi.load(requireContext());
    final LinearLayout form = createForm();
    final EditText url = addInput(form, R.string.voice_api_url, api.url(), InputType.TYPE_TEXT_VARIATION_URI);
    final EditText model = addInput(form, R.string.voice_api_model, api.model(), 0);
    final EditText voice = addInput(form, R.string.voice_api_voice, api.voice(), 0);
    final EditText key = addInput(form, R.string.voice_api_key, api.key(), InputType.TYPE_TEXT_VARIATION_PASSWORD);
    new MaterialAlertDialogBuilder(requireContext())
        .setTitle(R.string.voice_api_title)
        .setView(form)
        .setNegativeButton(R.string.cancel, null)
        .setPositiveButton(R.string.save,
                           (dialog, which) -> {
                             final VoiceApi changed =
                                 new VoiceApi(url.getText().toString().trim(), model.getText().toString().trim(),
                                              voice.getText().toString().trim(), key.getText().toString().trim());
                             changed.save(requireContext());
                             if (changed.isConfigured())
                               TtsPlayer.INSTANCE.setVoice(TtsPlayer.VOICE_API);
                             else
                             {
                               if (!changed.url().isEmpty())
                                 showToast(R.string.voice_api_wrong_url);
                               TtsPlayer.INSTANCE.reload();
                             }
                             updateTts();
                           })
        .show();
  }

  private void updateVoices()
  {
    final List<TtsPlayer.VoiceOption> voices = TtsPlayer.INSTANCE.getVoices();
    final CharSequence[] entries = new CharSequence[voices.size()];
    final CharSequence[] values = new CharSequence[voices.size()];
    final String current = Config.TTS.getVoice();
    final VoicePack pack = TtsPlayer.INSTANCE.getVoicePack();
    CharSequence summary = getString(R.string.pref_tts_unavailable);
    for (int i = 0; i < voices.size(); i++)
    {
      final TtsPlayer.VoiceOption voice = voices.get(i);
      values[i] = voice.id();
      if (voice.id().equals(TtsPlayer.VOICE_AUTO))
        entries[i] = getString(R.string.voice_auto);
      else if (voice.id().equals(TtsPlayer.VOICE_API))
        entries[i] = getString(R.string.voice_api_title);
      else
        entries[i] = voice.title();
      if (voice.id().equals(current))
        summary = entries[i];
    }
    if (TtsPlayer.INSTANCE.isVoiceReplaced())
      summary = getString(R.string.voice_replaced);
    else if (current.equals(TtsPlayer.VOICE_AUTO) && pack != null)
      summary = getString(R.string.voice_auto_now, pack.name);
    else if (pack != null && !pack.author.isEmpty())
      summary = pack.name + "\n" + pack.author + (pack.license.isEmpty() ? "" : ", " + pack.license);
    mVoice.setEntries(entries);
    mVoice.setEntryValues(values);
    mVoice.setValue(current);
    // The summary may contain any symbols, so it should not be used as a format string.
    mVoice.setSummary(summary.toString().replace("%", "%%"));
    mRemove.setVisible(pack != null && !pack.isBuiltIn());
    updateModelSummary();
  }

  private void updateTts()
  {
    enableListeners(false);

    updateVoices();
    final List<LanguageData> languages = TtsPlayer.INSTANCE.refreshLanguages();
    final LanguageData current = TtsPlayer.INSTANCE.getLanguage();
    final boolean available = current != null;
    final boolean enabled = available && TtsPlayer.isEnabled();
    mLanguages.clear();

    mGuide.setVisible(TtsPlayer.INSTANCE.isLanguageMissing());
    mTtsPrefEnabled.setEnabled(available);
    mTtsPrefEnabled.setChecked(enabled);
    mTtsPrefEnabled.setSummary(available ? null : getString(R.string.pref_tts_unavailable));
    mTtsPrefStreetNames.setVisible(enabled);
    mDetails.setVisible(enabled);
    mTtsPrefLanguages.setVisible(enabled);
    mTtsVolume.setVisible(enabled);
    mTtsVoiceTest.setVisible(enabled);
    mTtsLangInfo.setSummary(enabled ? R.string.prefs_languages_information : R.string.prefs_languages_information_off);

    final CharSequence[] entries = new CharSequence[languages.size()];
    final CharSequence[] values = new CharSequence[languages.size()];
    for (int i = 0; i < languages.size(); i++)
    {
      final LanguageData lang = languages.get(i);
      entries[i] = lang.name;
      values[i] = lang.internalCode;
      mLanguages.put(lang.internalCode, lang);
    }
    mTtsPrefLanguages.setEntries(entries);
    mTtsPrefLanguages.setEntryValues(values);
    mTtsPrefLanguages.setSummary(available ? current.name : null);
    mTtsPrefLanguages.setValue(available ? current.internalCode : null);

    enableListeners(true);
  }

  @SuppressWarnings("ConstantConditions")
  private void initVolume()
  {
    mTtsVolume = getPreference(getString(R.string.pref_tts_volume));
    mTtsVolume.setMin((int) (Config.TTS.Defaults.VOLUME_MIN * 100));
    mTtsVolume.setMax((int) (Config.TTS.Defaults.VOLUME_MAX * 100));
    mTtsVolume.setUpdatesContinuously(true);
    mTtsVolume.setOnPreferenceClickListener(preference -> {
      setTtsVolume(Config.TTS.Defaults.VOLUME);
      return true;
    });
    mTtsVolume.setOnPreferenceChangeListener((preference, newValue) -> {
      setTtsVolume(((float) ((int) newValue)) / 100);
      return true;
    });
    setTtsVolume(TtsPlayer.INSTANCE.getVolume());
  }

  private void setTtsVolume(final float volume)
  {
    final int volumeInt = (int) (volume * 100);
    mTtsVolume.setValue(volumeInt);
    mTtsVolume.setSummary(Integer.toString(volumeInt));
    TtsPlayer.INSTANCE.setVolume(volume);
  }

  private void initTtsLangInfoLink()
  {
    final Preference ttsLangInfoLink = getPreference(getString(R.string.pref_tts_info_link));
    final String ttsLinkText = getString(R.string.prefs_languages_information_off_link);
    final Spannable link = new SpannableString(ttsLinkText + "↗");
    // Set link color.
    link.setSpan(new ForegroundColorSpan(ContextCompat.getColor(
                     requireContext(),
                     UiUtils.getStyledResourceId(requireContext(), com.google.android.material.R.attr.colorSecondary))),
                 0, ttsLinkText.length(), 0);
    ttsLangInfoLink.setSummary(link);

    final String ttsInfoUrl = requireActivity().getString(R.string.tts_info_link);
    ttsLangInfoLink.setOnPreferenceClickListener(preference -> {
      Utils.openUrl(requireContext(), ttsInfoUrl);
      return false;
    });
  }

  private void initSpeedCamerasPrefs()
  {
    final ListPreference pref = getPreference(getString(R.string.pref_tts_speed_cameras));
    pref.setSummary(pref.getEntry());
    pref.setOnPreferenceChangeListener((preference, newValue) -> {
      final String speedCamModeValue = (String) newValue;
      final SpeedCameraMode newCamMode = SpeedCameraMode.valueOf(speedCamModeValue);
      final CharSequence summary = pref.getEntries()[newCamMode.ordinal()];
      pref.setSummary(summary);
      if (pref.getValue().equals(newValue))
        return true;

      onSpeedCamerasPrefChanged(newCamMode);
      return true;
    });
  }

  private void onSpeedCamerasPrefChanged(@NonNull SpeedCameraMode newCamMode)
  {
    Framework.setSpeedCamerasMode(newCamMode);
  }
}
