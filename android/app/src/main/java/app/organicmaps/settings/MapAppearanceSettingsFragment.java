package app.organicmaps.settings;
import android.os.Bundle;
import android.text.InputType;
import android.util.Log;
import android.view.View;
import android.widget.EditText;
import android.widget.Toast;
import androidx.annotation.Keep;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.preference.ListPreference;
import androidx.preference.Preference;
import androidx.preference.SeekBarPreference;
import androidx.preference.TwoStatePreference;

import app.organicmaps.R;
import app.organicmaps.editor.MapLanguagesFragment;
import app.organicmaps.sdk.Framework;
import app.organicmaps.sdk.editor.data.Language;
import app.organicmaps.sdk.settings.MapLanguageCode;
import app.organicmaps.sdk.util.Config;
import app.organicmaps.sdk.util.PowerManagment;
import app.organicmaps.util.Utils;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.util.Locale;

@Keep
public class MapAppearanceSettingsFragment extends BaseXmlSettingsFragment implements MapLanguagesFragment.Listener
{
  private static final String ONLINE_MAP_SOURCE = "online_map_source";

  private void updateOnlineMapSummary()
  {
    final String url = Framework.nativeGetOnlineMapUrl();
    final OnlineMapSource source = OnlineMapSource.fromUrl(url);
    getPreference(ONLINE_MAP_SOURCE).setSummary(source == OnlineMapSource.CUSTOM ? url : getString(source.title));
  }

  private void setOnlineMapUrl(@NonNull String url)
  {
    Framework.nativeSetOnlineMapUrl(url);
    updateOnlineMapSummary();
  }

  private void chooseOnlineMapSource()
  {
    final OnlineMapSource[] sources = OnlineMapSource.values();
    final String[] titles = new String[sources.length];
    for (int i = 0; i < sources.length; ++i)
      titles[i] = getString(sources[i].title);
    final int current = OnlineMapSource.fromUrl(Framework.nativeGetOnlineMapUrl()).ordinal();
    new MaterialAlertDialogBuilder(requireContext(), R.style.MwmTheme_AlertDialog)
        .setTitle(R.string.online_map_source)
        .setSingleChoiceItems(titles, current,
                              (dialog, which) -> {
                                dialog.dismiss();
                                if (sources[which] == OnlineMapSource.CUSTOM)
                                  editOnlineMapUrl();
                                else
                                  setOnlineMapUrl(sources[which].url);
                              })
        .setNegativeButton(R.string.cancel, null)
        .show();
  }

  private void editOnlineMapUrl()
  {
    final String url = Framework.nativeGetOnlineMapUrl();
    final EditText edit = new EditText(requireContext());
    edit.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
    edit.setHint("https://example.com/planet.json");
    if (OnlineMapSource.fromUrl(url) == OnlineMapSource.CUSTOM)
      edit.setText(url);
    new MaterialAlertDialogBuilder(requireContext(), R.style.MwmTheme_AlertDialog)
        .setTitle(R.string.online_map_custom)
        .setMessage(R.string.online_map_custom_hint)
        .setView(edit)
        .setNegativeButton(R.string.cancel, null)
        .setPositiveButton(R.string.ok,
                           (dialog, which) -> {
                             final String newUrl = edit.getText().toString().trim();
                             if (newUrl.startsWith("https://") || newUrl.startsWith("http://"))
                               setOnlineMapUrl(newUrl);
                             else
                               Toast.makeText(requireContext(), R.string.online_map_wrong_url, Toast.LENGTH_LONG).show();
                           })
        .show();
  }

  @Override
  protected int getXmlResources()
  {
    return R.xml.prefs_map_appearance;
  }

  @Override
  public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState)
  {
    super.onViewCreated(view, savedInstanceState);

    init3dModePrefsCallbacks();
    initLargeFontSizePrefsCallbacks();
    initTransliterationPrefsCallbacks();
    initAlternativeMapLanguageHandlingCallbacks();
    initBookmarksTextPlacementPrefsCallbacks();
  }

  @Override
  public void onResume()
  {
    super.onResume();
    updateMapLanguageCodeSummary();
    updateOnlineMapSummary();
  }

  @Override
  public boolean onPreferenceTreeClick(Preference preference)
  {
    final String key = preference.getKey();
    if (key == null)
      return super.onPreferenceTreeClick(preference);

    if (key.equals(ONLINE_MAP_SOURCE))
    {
      chooseOnlineMapSource();
      return true;
    }
    if (key.equals(getString(R.string.pref_map_locale)))
    {
      MapLanguagesFragment langFragment = (MapLanguagesFragment) getSettingsActivity().stackFragment(
          MapLanguagesFragment.class, getString(R.string.change_map_locale), null);
      langFragment.setListener(this);
    }
    return super.onPreferenceTreeClick(preference);
  }

  @Override
  public void onMapLanguageSelected(Language language)
  {
    MapLanguageCode.setMapLanguageCode(language.code);
    getSettingsActivity().onBackPressed();
  }

  private void updateMapLanguageCodeSummary()
  {
    final Preference pref = getPreference(getString(R.string.pref_map_locale));
    String mapLanguageCode = MapLanguageCode.getMapLanguageCode();
    if (mapLanguageCode.equals(Language.AUTO_LANG_CODE))
      pref.setSummary(R.string.auto);
    else if (mapLanguageCode.equals(Language.DEFAULT_LANG_CODE))
      pref.setSummary(R.string.pref_maplanguage_local);
    else
      pref.setSummary(new Locale(mapLanguageCode).getDisplayLanguage());
  }

  private void initLargeFontSizePrefsCallbacks()
  {
    final SeekBarPreference pref = getPreference(getString(R.string.pref_font_scale_factor));
    pref.setValue((int) (Config.getFontScaleFactor() * 4.0));
    pref.setSummaryProvider((preference) -> pref.getValue() * 25 + "%");
    pref.setOnPreferenceChangeListener((preference, newValue) -> {
      final double oldVal = Config.getFontScaleFactor();
      final double newVal = ((Integer) newValue).doubleValue() / 4.0;
      if (oldVal != newVal)
      {
        Config.setFontScaleFactor(newVal);
        pref.setSummaryProvider(pref.getSummaryProvider()); // hack to trigger updating summary
      }
      return true;
    });
  }

  private void initAlternativeMapLanguageHandlingCallbacks()
  {
    final ListPreference pref = getPreference(getString(R.string.pref_alt_map_lang_handling_key));
    pref.setValue(String.valueOf(Config.getAlternativeMapLanguageHandling()));
    pref.setSummary(pref.getEntry());
    pref.setOnPreferenceChangeListener((preference, newValue) -> {
      final int alternativeMapLanguageHandling = Integer.parseInt((String) newValue);
      Config.setAlternativeMapLanguageHandling(alternativeMapLanguageHandling);
      preference.setSummary(pref.getEntries()[alternativeMapLanguageHandling]);
      return true;
    });
  }

  private void initBookmarksTextPlacementPrefsCallbacks()
  {
    final Preference pref = getPreference(getString(R.string.pref_bookmarks_text_placement));
    ((TwoStatePreference) pref).setChecked(Framework.nativeGetShowBookmarkLabels());
    pref.setOnPreferenceChangeListener((preference, newValue) -> {
      final boolean oldVal = Framework.nativeGetShowBookmarkLabels();
      final boolean newVal = (Boolean) newValue;
      if (oldVal != newVal)
        Framework.nativeSetShowBookmarkLabels(newVal);
      return true;
    });
  }


  private void initTransliterationPrefsCallbacks()
  {
    final Preference pref = getPreference(getString(R.string.pref_transliteration));
    ((TwoStatePreference) pref).setChecked(Config.isTransliteration());
    pref.setOnPreferenceChangeListener((preference, newValue) -> {
      final boolean oldVal = Config.isTransliteration();
      final boolean newVal = (Boolean) newValue;
      if (oldVal != newVal)
        Config.setTransliteration(newVal);
      return true;
    });
  }

  private void init3dModePrefsCallbacks()
  {
    final TwoStatePreference pref = getPreference(getString(R.string.pref_3d_buildings));
    final Framework.Params3dMode _3d = new Framework.Params3dMode();
    Framework.nativeGet3dMode(_3d);

    // Check power management: high-power mode disables 3D buildings
    @PowerManagment.SchemeType int powerScheme = PowerManagment.getScheme();
    if (powerScheme == PowerManagment.HIGH)
    {
      pref.setShouldDisableView(true);
      pref.setEnabled(false);
      pref.setSummary(getString(R.string.pref_map_3d_buildings_disabled_summary));
      pref.setChecked(false);
    }
    else
    {
      pref.setShouldDisableView(false);
      pref.setEnabled(true);
      pref.setSummary("");
      pref.setChecked(_3d.buildings);
    }

    pref.setOnPreferenceChangeListener((preference, newValue) -> {
      Framework.Params3dMode current = new Framework.Params3dMode();
      Framework.nativeGet3dMode(current);
      Framework.nativeSet3dMode(current.enabled, (Boolean) newValue);
      return true;
    });
  }
}
