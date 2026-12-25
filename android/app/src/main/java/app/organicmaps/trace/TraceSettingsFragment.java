package app.organicmaps.trace;

import android.content.Intent;
import android.os.Bundle;
import android.view.View;
import android.widget.Toast;
import androidx.annotation.Keep;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.preference.ListPreference;
import androidx.preference.Preference;
import androidx.preference.TwoStatePreference;
import app.organicmaps.R;
import app.organicmaps.editor.OsmLoginActivity;
import app.organicmaps.sdk.editor.OsmOAuth;
import app.organicmaps.settings.BaseXmlSettingsFragment;

@Keep
public class TraceSettingsFragment extends BaseXmlSettingsFragment
{
  @Override
  protected int getXmlResources()
  {
    return R.xml.prefs_osm_trace;
  }

  @Override
  public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState)
  {
    super.onViewCreated(view, savedInstanceState);

    getPreference(getString(R.string.pref_osm_trace_upload)).setOnPreferenceChangeListener((pref, value) -> {
      final boolean enable = (Boolean) value;
      if (enable && !TraceSettings.isPermitted(requireContext()))
      {
        startActivity(new Intent(requireContext(), OsmLoginActivity.class)
                          .putExtra(OsmLoginActivity.EXTRA_WITH_TRACE_UPLOAD, true));
        return false;
      }
      TraceSettings.setEnabled(requireContext(), enable);
      TraceUploadWork.enqueue(requireContext(), true /* now */);
      return true;
    });

    final ListPreference visibility = getPreference(getString(R.string.pref_osm_trace_visibility));
    visibility.setValue(TraceSettings.getVisibility(requireContext()));
    visibility.setOnPreferenceChangeListener((pref, value) -> {
      TraceSettings.setVisibility(requireContext(), (String) value);
      return true;
    });

    getPreference(getString(R.string.pref_osm_trace_retry)).setOnPreferenceClickListener(pref -> {
      if (TraceSettings.isEnabled(requireContext()))
      {
        TraceUploadWork.enqueue(requireContext(), true /* now */);
        Toast.makeText(requireContext(), R.string.osm_trace_retry_started, Toast.LENGTH_SHORT).show();
      }
      else
        Toast.makeText(requireContext(), R.string.osm_trace_retry_disabled, Toast.LENGTH_SHORT).show();
      return true;
    });
  }

  @Override
  public void onResume()
  {
    super.onResume();
    final TwoStatePreference upload = getPreference(getString(R.string.pref_osm_trace_upload));
    upload.setChecked(TraceSettings.isEnabled(requireContext()));
    upload.setSummary(TraceSettings.isPermitted(requireContext())
                          ? getString(R.string.osm_trace_upload_account, OsmOAuth.getUsername())
                          : getString(R.string.osm_trace_upload_login));

    final int pending = TraceSettings.getQueue(requireContext()).size();
    final Preference retry = getPreference(getString(R.string.pref_osm_trace_retry));
    retry.setVisible(pending > 0);
    retry.setSummary(getString(R.string.osm_trace_pending, pending));
  }
}
