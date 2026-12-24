package app.organicmaps.widget.placepage.sections;

import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.PickVisualMediaRequest;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.fragment.app.Fragment;
import androidx.lifecycle.Observer;
import androidx.lifecycle.ViewModelProvider;
import app.organicmaps.MwmApplication;
import app.organicmaps.R;
import app.organicmaps.sdk.bookmarks.data.MapObject;
import app.organicmaps.sdk.util.concurrency.UiThread;
import app.organicmaps.sdk.util.log.Logger;
import app.organicmaps.util.Utils;
import app.organicmaps.widget.placepage.PlacePageViewModel;
import app.organicmaps.widget.placepage.PlacePhotos;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class PlacePagePhotosFragment extends Fragment implements Observer<MapObject>
{
  private static final String TAG = PlacePagePhotosFragment.class.getSimpleName();

  private PlacePageViewModel mViewModel;
  private LinearLayout mPhotos;
  @Nullable
  private MapObject mMapObject;
  /// Results for a previous place are ignored.
  private int mGeneration;
  private ExecutorService mExecutor;

  private final ActivityResultLauncher<PickVisualMediaRequest> mPicker =
      registerForActivityResult(new ActivityResultContracts.PickVisualMedia(), this::onPhotoPicked);

  @Nullable
  @Override
  public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
                           @Nullable Bundle savedInstanceState)
  {
    mViewModel = new ViewModelProvider(requireActivity()).get(PlacePageViewModel.class);
    return inflater.inflate(R.layout.place_page_photos_fragment, container, false);
  }

  @Override
  public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState)
  {
    super.onViewCreated(view, savedInstanceState);
    mExecutor = Executors.newFixedThreadPool(2);
    mPhotos = view.findViewById(R.id.photos);
    view.findViewById(R.id.add_photo)
        .setOnClickListener(v
                            -> mPicker.launch(new PickVisualMediaRequest.Builder()
                                                  .setMediaType(ActivityResultContracts.PickVisualMedia.ImageOnly.INSTANCE)
                                                  .build()));
  }

  @Override
  public void onDestroyView()
  {
    mGeneration++;
    mMapObject = null;
    mExecutor.shutdownNow();
    super.onDestroyView();
  }

  @Override
  public void onStart()
  {
    super.onStart();
    mViewModel.getMapObject().observe(requireActivity(), this);
  }

  @Override
  public void onStop()
  {
    super.onStop();
    mViewModel.getMapObject().removeObserver(this);
  }

  @Override
  public void onChanged(@Nullable MapObject object)
  {
    if (object == null || (mMapObject != null && mMapObject.sameAs(object)))
      return;
    mMapObject = object;
    reload();
  }

  private void onPhotoPicked(@Nullable Uri uri)
  {
    final MapObject object = mMapObject != null ? mMapObject : mViewModel.getMapObject().getValue();
    if (uri == null || object == null)
      return;
    final MwmApplication application = MwmApplication.from(requireContext());
    mExecutor.execute(() -> {
      boolean saved = false;
      try
      {
        PlacePhotos.addLocal(application, object, uri);
        saved = true;
      }
      catch (IOException | RuntimeException e)
      {
        Logger.e(TAG, "Can't add a photo", e);
      }
      final boolean success = saved;
      UiThread.run(() -> {
        if (!success)
          Toast.makeText(application, R.string.photo_add_failed, Toast.LENGTH_LONG).show();
        else if (isAdded() && object == mMapObject)
          reload();
      });
    });
  }

  private void reload()
  {
    final MapObject object = mMapObject;
    if (object == null)
      return;
    final int generation = ++mGeneration;
    mPhotos.removeAllViews();
    showPhotos(PlacePhotos.getLocal(requireContext(), object), generation);

    if (!MwmApplication.prefs(requireContext()).getBoolean(getString(R.string.pref_online_photos), true)
        || object.isMyPosition())
      return;
    mExecutor.execute(() -> {
      final List<PlacePhotos.Photo> photos = PlacePhotos.findOnline(object);
      UiThread.run(() -> {
        if (generation == mGeneration)
          showPhotos(photos, generation);
      });
    });
  }

  private void showPhotos(@NonNull List<PlacePhotos.Photo> photos, int generation)
  {
    for (PlacePhotos.Photo photo : photos)
    {
      final View item = getLayoutInflater().inflate(R.layout.item_place_photo, mPhotos, false);
      final TextView credit = item.findViewById(R.id.credit);
      credit.setText(photo.credit());
      credit.setVisibility(photo.credit().isEmpty() ? View.GONE : View.VISIBLE);
      item.setContentDescription(getString(R.string.photo) + " " + photo.credit());
      if (photo.file() != null)
        item.setOnLongClickListener(v -> {
          confirmDeletion(photo);
          return true;
        });
      else if (!TextUtils.isEmpty(photo.page()))
        item.setOnClickListener(v -> Utils.openUrl(requireContext(), photo.page()));
      item.setVisibility(View.GONE);
      mPhotos.addView(item);

      mExecutor.execute(() -> {
        try
        {
          final Bitmap bitmap = PlacePhotos.load(photo);
          UiThread.run(() -> {
            if (generation != mGeneration)
              return;
            ((ImageView) item.findViewById(R.id.image)).setImageBitmap(bitmap);
            item.setVisibility(View.VISIBLE);
          });
        }
        catch (IOException e)
        {
          Logger.w(TAG, "Can't load a photo", e);
        }
      });
    }
  }

  private void confirmDeletion(@NonNull PlacePhotos.Photo photo)
  {
    new MaterialAlertDialogBuilder(requireContext())
        .setTitle(R.string.photo_delete)
        .setNegativeButton(R.string.cancel, null)
        .setPositiveButton(R.string.delete,
                           (dialog, which) -> {
                             if (photo.file().delete())
                               reload();
                           })
        .show();
  }
}
