package app.organicmaps.routing;

import android.app.Activity;
import android.view.View;
import androidx.annotation.NonNull;
import androidx.annotation.StringRes;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;
import app.organicmaps.R;
import app.organicmaps.sdk.Router;
import app.organicmaps.sdk.routing.RouteAlternatives;
import app.organicmaps.sdk.routing.RoutePreference;
import app.organicmaps.sdk.routing.RouteSummary;
import app.organicmaps.sdk.routing.RoutingController;
import app.organicmaps.util.UiUtils;
import com.google.android.material.bottomsheet.BottomSheetDialog;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.chip.Chip;
import com.google.android.material.chip.ChipGroup;

/** Cards of the built routes and the route preference selector. */
final class RouteCardsController
{
  @NonNull
  private final Activity mActivity;
  @NonNull
  private final View mPanel;
  @NonNull
  private final MaterialButton mPreferenceButton;
  @NonNull
  private final RecyclerView mCards;
  @NonNull
  private final RouteCardsAdapter mAdapter;

  RouteCardsController(@NonNull Activity activity, @NonNull View panel)
  {
    mActivity = activity;
    mPanel = panel;
    mPreferenceButton = panel.findViewById(R.id.btn__route_preference);
    mPreferenceButton.setOnClickListener(v -> showPreferences());

    mAdapter = new RouteCardsAdapter(RouteAlternatives::select);
    mCards = panel.findViewById(R.id.route_cards);
    mCards.setLayoutManager(new LinearLayoutManager(activity, LinearLayoutManager.HORIZONTAL, false));
    mCards.setItemAnimator(null);
    mCards.setAdapter(mAdapter);
  }

  /** @return true if there is at least one card. */
  boolean show()
  {
    final Router router = RoutingController.get().getLastRouterType();
    final RouteSummary[] routes = RouteAlternatives.getRoutes();
    final int selected = RouteAlternatives.getSelectedIndex();

    final boolean hasPreferences = !RoutePreference.getSupported(router).isEmpty();
    UiUtils.showIf(hasPreferences, mPreferenceButton);
    if (hasPreferences)
    {
      mPreferenceButton.setText(mActivity.getString(R.string.route_preference_value,
                                                    mActivity.getString(getTitle(RoutePreference.get(router)))));
    }

    mAdapter.setRoutes(routes, selected, router == Router.Vehicle);
    if (routes.length > 0)
      mCards.scrollToPosition(selected);

    UiUtils.showIf(hasPreferences || routes.length > 0, mPanel);
    return routes.length > 0;
  }

  void hide()
  {
    UiUtils.hide(mPanel);
  }

  private void showPreferences()
  {
    final Router router = RoutingController.get().getLastRouterType();
    final RoutePreference current = RoutePreference.get(router);

    final BottomSheetDialog dialog = new BottomSheetDialog(mActivity);
    dialog.setContentView(R.layout.bottom_sheet_route_preference);
    final ChipGroup group = dialog.findViewById(R.id.route_preferences);
    if (group == null)
      return;

    for (RoutePreference preference : RoutePreference.getSupported(router))
    {
      final Chip chip = new Chip(group.getContext(), null, com.google.android.material.R.attr.chipStyle);
      chip.setId(View.generateViewId());
      chip.setText(getTitle(preference));
      chip.setCheckable(true);
      chip.setChecked(preference == current);
      chip.setOnClickListener(v -> {
        dialog.dismiss();
        if (preference == current)
          return;
        RoutePreference.set(router, preference);
        RoutingController.get().checkAndBuildRoute();
      });
      group.addView(chip);
    }
    dialog.show();
  }

  @StringRes
  private static int getTitle(@NonNull RoutePreference preference)
  {
    return switch (preference)
    {
      case Recommended -> R.string.route_preference_recommended;
      case PreferMotorways -> R.string.route_preference_motorways;
      case AvoidMotorways -> R.string.route_preference_no_motorways;
      case AvoidTolls -> R.string.route_preference_no_tolls;
      case BigRoads -> R.string.route_preference_big_roads;
      case Fastest -> R.string.route_preference_fastest;
      case Shortest -> R.string.route_preference_shortest;
      case SmallRoads -> R.string.route_preference_small_roads;
      case AvoidSteps -> R.string.route_preference_no_steps;
    };
  }
}
