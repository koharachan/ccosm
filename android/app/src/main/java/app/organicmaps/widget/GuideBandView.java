package app.organicmaps.widget;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PathMeasure;
import android.graphics.PointF;
import android.os.SystemClock;
import android.util.AttributeSet;
import android.view.View;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import app.organicmaps.routing.DirectionSign;
import app.organicmaps.sdk.Framework;

/// The light band which goes along the route on the map, then through the recommended lane to the direction sign.
/// It is drawn above the map and under the sign.
public class GuideBandView extends View
{
  private static final int FRAME_MS = 50;
  private static final int CHEVRON_PERIOD_MS = 700;

  private static final float WIDTH = 10;
  private static final float GLOW_WIDTH = 24;
  private static final float CHEVRON_STEP = 26;
  private static final float MIN_CONNECTOR = 64;
  private static final float MIN_AFTER_TURN = 8;

  private final float mDp;
  private final Paint mPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final Path mPath = new Path();
  private final Path mChevron = new Path();
  private final PathMeasure mMeasure = new PathMeasure();
  private final int[] mLocation = new int[2];

  @Nullable
  private DirectionSignView mSignView;

  public GuideBandView(Context context, @Nullable AttributeSet attrs)
  {
    super(context, attrs);
    mDp = getResources().getDisplayMetrics().density;
    mPaint.setStrokeCap(Paint.Cap.ROUND);
    mPaint.setStrokeJoin(Paint.Join.ROUND);
    mPaint.setStyle(Paint.Style.STROKE);
  }

  public void setSignView(@NonNull DirectionSignView signView)
  {
    mSignView = signView;
  }

  @Override
  protected void onDraw(@NonNull Canvas canvas)
  {
    final DirectionSign sign = mSignView == null ? null : mSignView.getSign();
    if (sign == null || !sign.showBand())
      return;

    final PointF bottom = offset(mSignView.getBottomPoint());
    final PointF laneTop = mSignView.getLaneTop();
    if (laneTop != null)
    {
      final PointF lane = offset(laneTop);
      final PointF arrow = offset(mSignView.getArrowBottom());
      final float middle = (lane.y + arrow.y) / 2;
      mPath.rewind();
      mPath.moveTo(lane.x, lane.y);
      mPath.cubicTo(lane.x, middle, arrow.x, middle, arrow.x, arrow.y);
      drawBand(canvas, true /* isBright */);
    }
    final PointF end = makeMapPath(bottom.y + MIN_CONNECTOR * mDp);
    if (end != null)
    {
      drawBand(canvas, true /* isBright */);
      // This part isn't a road, so it is less bright.
      final float middle = (end.y + bottom.y) / 2;
      mPath.rewind();
      mPath.moveTo(end.x, end.y);
      mPath.cubicTo(end.x, middle, bottom.x, middle, bottom.x, bottom.y);
      drawBand(canvas, false /* isBright */);
    }

    // The map moves between updates of the position.
    postInvalidateDelayed(FRAME_MS);
  }

  /// Makes the path along the route while it is visible.
  /// @return The end of the path or null if there is nothing to draw.
  @Nullable
  private PointF makeMapPath(float minY)
  {
    final float[] points = Framework.nativeGetGuidePoints();
    if (points == null)
      return null;

    // The map takes the whole window.
    getLocationInWindow(mLocation);
    final int turn = (int) points[0];
    final int last = points.length / 2 - 1;
    // The map is zoomed out to show the whole route.
    if (isInside(points[1 + 2 * turn] - mLocation[0], points[2 + 2 * turn] - mLocation[1], minY)
        && getLength(points, turn, last) < MIN_AFTER_TURN * mDp)
      return null;

    mPath.rewind();
    float x = 0;
    float y = 0;
    for (int i = 0; i <= last; ++i)
    {
      float nextX = points[1 + 2 * i] - mLocation[0];
      float nextY = points[2 + 2 * i] - mLocation[1];
      final boolean isInside = isInside(nextX, nextY, minY);
      if (i == 0)
      {
        // The map is moved by the user.
        if (!isInside)
          return null;
        mPath.moveTo(nextX, nextY);
      }
      else
      {
        if (!isInside)
        {
          // Looks for the border.
          float inside = 0;
          float outside = 1;
          for (int step = 0; step < 10; ++step)
          {
            final float middle = (inside + outside) / 2;
            if (isInside(x + (nextX - x) * middle, y + (nextY - y) * middle, minY))
              inside = middle;
            else
              outside = middle;
          }
          nextX = x + (nextX - x) * inside;
          nextY = y + (nextY - y) * inside;
        }
        mPath.lineTo(nextX, nextY);
      }
      x = nextX;
      y = nextY;
      if (!isInside)
        break;
    }

    return new PointF(x, y);
  }

  private static float getLength(@NonNull float[] points, int from, int to)
  {
    float length = 0;
    for (int i = from; i < to; ++i)
      length += (float) Math.hypot(points[3 + 2 * i] - points[1 + 2 * i], points[4 + 2 * i] - points[2 + 2 * i]);
    return length;
  }

  private boolean isInside(float x, float y, float minY)
  {
    return x >= 0 && x <= getWidth() && y >= minY && y <= getHeight();
  }

  private void drawBand(@NonNull Canvas canvas, boolean isBright)
  {
    mPaint.setColor(DirectionSignView.GUIDE_COLOR);
    mPaint.setAlpha(0x50);
    mPaint.setStrokeWidth(GLOW_WIDTH * mDp);
    canvas.drawPath(mPath, mPaint);
    if (isBright)
    {
      mPaint.setAlpha(0xD0);
      mPaint.setStrokeWidth(WIDTH * mDp);
      canvas.drawPath(mPath, mPaint);
    }

    mPaint.setColor(Color.WHITE);
    mPaint.setStrokeWidth(2.5f * mDp);
    mMeasure.setPath(mPath, false);
    final float step = CHEVRON_STEP * mDp;
    final float phase = (float) (SystemClock.uptimeMillis() % CHEVRON_PERIOD_MS) / CHEVRON_PERIOD_MS;
    final float size = 4 * mDp;
    final float[] pos = new float[2];
    final float[] tan = new float[2];
    for (float d = step * phase; d < mMeasure.getLength(); d += step)
    {
      if (!mMeasure.getPosTan(d, pos, tan))
        break;
      mChevron.rewind();
      mChevron.moveTo(pos[0] - (tan[0] + tan[1]) * size, pos[1] - (tan[1] - tan[0]) * size);
      mChevron.lineTo(pos[0], pos[1]);
      mChevron.lineTo(pos[0] - (tan[0] - tan[1]) * size, pos[1] - (tan[1] + tan[0]) * size);
      canvas.drawPath(mChevron, mPaint);
    }
  }

  @NonNull
  private PointF offset(@NonNull PointF point)
  {
    point.offset(mSignView.getLeft() - getLeft(), mSignView.getTop() - getTop());
    return point;
  }
}
