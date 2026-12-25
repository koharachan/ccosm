package app.organicmaps.routing;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.drawable.Drawable;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import androidx.annotation.DrawableRes;
import androidx.annotation.NonNull;
import androidx.core.content.ContextCompat;
import androidx.recyclerview.widget.RecyclerView;
import app.organicmaps.R;
import app.organicmaps.sdk.Framework;
import app.organicmaps.sdk.routing.RouteSummary;
import app.organicmaps.sdk.util.StringUtils;
import app.organicmaps.util.ThemeUtils;
import app.organicmaps.util.UiUtils;
import app.organicmaps.util.Utils;
import com.google.android.material.card.MaterialCardView;
import com.google.android.material.textview.MaterialTextView;
import java.util.Objects;

final class RouteCardsAdapter extends RecyclerView.Adapter<RouteCardsAdapter.ViewHolder>
{
  interface OnRouteSelectedListener
  {
    void onRouteSelected(int index);
  }

  @NonNull
  private final OnRouteSelectedListener mListener;
  @NonNull
  private RouteSummary[] mRoutes = new RouteSummary[0];
  private int mSelected;
  private boolean mShowTrafficLights;

  RouteCardsAdapter(@NonNull OnRouteSelectedListener listener)
  {
    mListener = listener;
  }

  @SuppressLint("NotifyDataSetChanged")
  void setRoutes(@NonNull RouteSummary[] routes, int selected, boolean showTrafficLights)
  {
    mRoutes = routes;
    mSelected = selected;
    mShowTrafficLights = showTrafficLights;
    notifyDataSetChanged();
  }

  @NonNull
  @Override
  public ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType)
  {
    return new ViewHolder(LayoutInflater.from(parent.getContext()).inflate(R.layout.item_route_card, parent, false));
  }

  @Override
  public void onBindViewHolder(@NonNull ViewHolder holder, int position)
  {
    holder.bind(mRoutes[position], position);
  }

  @Override
  public int getItemCount()
  {
    return mRoutes.length;
  }

  @NonNull
  private static String getLabel(@NonNull Context context, @NonNull RouteSummary route, int position)
  {
    return switch (route.label)
    {
      case Recommended -> context.getString(R.string.route_label_recommended);
      case Fastest -> context.getString(R.string.route_label_fastest);
      case Shortest -> context.getString(R.string.route_label_shortest);
      case NoTolls -> context.getString(R.string.route_label_no_tolls);
      case NoMotorways -> context.getString(R.string.route_label_no_motorways);
      case BigRoads -> context.getString(R.string.route_label_big_roads);
      case SmallRoads -> context.getString(R.string.route_label_small_roads);
      case Alternative -> context.getString(R.string.route_label_alternative, position + 1);
    };
  }

  private static int dpToPx(@NonNull Context context, int dp)
  {
    return Math.round(dp * context.getResources().getDisplayMetrics().density);
  }

  final class ViewHolder extends RecyclerView.ViewHolder
  {
    @NonNull
    private final MaterialCardView mCard;
    @NonNull
    private final MaterialTextView mLabel;
    @NonNull
    private final MaterialTextView mTime;
    @NonNull
    private final MaterialTextView mDistance;
    @NonNull
    private final MaterialTextView mExtra;

    ViewHolder(@NonNull View itemView)
    {
      super(itemView);
      mCard = (MaterialCardView) itemView;
      mLabel = itemView.findViewById(R.id.route_card_label);
      mTime = itemView.findViewById(R.id.route_card_time);
      mDistance = itemView.findViewById(R.id.route_card_distance);
      mExtra = itemView.findViewById(R.id.route_card_extra);
      mCard.setOnClickListener(v -> {
        final int position = getBindingAdapterPosition();
        if (position != RecyclerView.NO_POSITION && position != mSelected)
          mListener.onRouteSelected(position);
      });
    }

    void bind(@NonNull RouteSummary route, int position)
    {
      final Context context = itemView.getContext();
      final boolean isSelected = position == mSelected;
      final int accent = ThemeUtils.getColor(context, androidx.appcompat.R.attr.colorAccent);
      final int primary = ThemeUtils.getColor(context, android.R.attr.textColorPrimary);
      final int secondary = ThemeUtils.getColor(context, android.R.attr.textColorSecondary);

      mCard.setSelected(isSelected);
      mCard.setStrokeColor(isSelected ? accent : secondary);
      mCard.setStrokeWidth(dpToPx(context, isSelected ? 2 : 1));

      mLabel.setText(getLabel(context, route, position));
      mLabel.setTextColor(isSelected ? accent : secondary);
      mTime.setText(
          Utils.formatRoutingTime(context, route.timeSec, R.dimen.text_size_body_3, R.dimen.text_size_body_1));
      mTime.setTextColor(isSelected ? accent : primary);
      mDistance.setText(StringUtils.nativeFormatDistance(route.distanceM).toString(context));

      if (mShowTrafficLights && route.trafficLights >= 0)
        setExtra(R.drawable.ic_traffic_light, String.valueOf(route.trafficLights),
                 context.getString(R.string.route_traffic_lights, route.trafficLights));
      else if (!mShowTrafficLights && route.ascentM >= 0)
      {
        final String ascent = Framework.nativeFormatAltitude(route.ascentM);
        setExtra(R.drawable.ic_ascent, ascent, context.getString(R.string.route_ascent, ascent));
      }
      else
        UiUtils.hide(mExtra);
    }

    private void setExtra(@DrawableRes int icon, @NonNull String text, @NonNull String description)
    {
      final Context context = itemView.getContext();
      final Drawable drawable = Objects.requireNonNull(ContextCompat.getDrawable(context, icon)).mutate();
      final int size = dpToPx(context, 16);
      drawable.setBounds(0, 0, size, size);
      drawable.setTint(ThemeUtils.getColor(context, android.R.attr.textColorSecondary));
      mExtra.setCompoundDrawablesRelative(drawable, null, null, null);
      mExtra.setText(text);
      mExtra.setContentDescription(description);
      UiUtils.show(mExtra);
    }
  }
}
