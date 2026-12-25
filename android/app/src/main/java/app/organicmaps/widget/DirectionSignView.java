package app.organicmaps.widget;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.PointF;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.text.TextUtils;
import android.util.AttributeSet;
import android.view.View;
import android.view.animation.LinearInterpolator;
import androidx.annotation.ColorInt;
import androidx.annotation.DrawableRes;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.content.res.AppCompatResources;
import app.organicmaps.R;
import app.organicmaps.routing.DirectionSign;
import app.organicmaps.sdk.routing.CarDirection;
import app.organicmaps.sdk.routing.LaneInfo;
import app.organicmaps.sdk.routing.LaneWay;
import java.util.Arrays;
import java.util.Objects;

/// A road sign like the ones above Chinese roads with lanes under it. It becomes bigger when the turn is closer.
public class DirectionSignView extends View
{
  @ColorInt
  static final int GUIDE_COLOR = Color.rgb(0x19, 0xD3, 0xFF);

  @ColorInt
  private static final int GREEN = Color.rgb(0x00, 0x7A, 0x4D);
  @ColorInt
  private static final int BLUE = Color.rgb(0x00, 0x56, 0xB8);
  @ColorInt
  private static final int RED = Color.rgb(0xD0, 0x1C, 0x1F);
  @ColorInt
  private static final int YELLOW = Color.rgb(0xFF, 0xD1, 0x00);
  @ColorInt
  private static final int ASPHALT = Color.rgb(0x2B, 0x2F, 0x36);

  private static final float MIN_SCALE = 0.72f;
  // GPS updates once per second.
  private static final int SCALE_DURATION_MS = 1000;

  // Sizes in dp for the biggest sign.
  private static final float MARGIN = 6;
  private static final float TAB_HEIGHT = 28;
  private static final float PADDING = 14;
  private static final float ARROW = 64;
  private static final float ARROW_COLUMN = 92;
  private static final float SHIELD_HEIGHT = 26;
  private static final float LANES_GAP = 16;
  private static final float LANES_HEIGHT = 56;
  private static final float LANE_WIDTH = 48;

  private final float mDp;
  private final Paint mPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final TextPaint mText = new TextPaint(Paint.ANTI_ALIAS_FLAG);
  private final RectF mRect = new RectF();
  private final RectF mPlate = new RectF();

  @Nullable
  private DirectionSign mSign;
  private LaneInfo[] mLanes = new LaneInfo[0];
  private String mDistance = "";
  @Nullable
  private CarDirection mNextDirection;
  @Nullable
  private Drawable mNextTurn;
  @Nullable
  private Drawable mArrow;
  private Drawable[] mLaneArrows = new Drawable[0];
  @Nullable
  private StaticLayout mMain;
  @Nullable
  private StaticLayout mSecondary;

  private float mScale = MIN_SCALE;
  @Nullable
  private ValueAnimator mScaleAnimator;

  public DirectionSignView(Context context, @Nullable AttributeSet attrs)
  {
    super(context, attrs);
    mDp = getResources().getDisplayMetrics().density;
    mText.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
  }

  /// @param nextDirection the turn just after this one or a value without an icon.
  public void setSign(@Nullable DirectionSign sign, @Nullable LaneInfo[] lanes, @NonNull String distance,
                      @NonNull CarDirection nextDirection)
  {
    final LaneInfo[] newLanes = lanes == null ? new LaneInfo[0] : lanes;
    // It is called for every event of the compass, but the content is rarely changed.
    if (sign != null && sign.equals(mSign) && distance.equals(mDistance) && nextDirection == mNextDirection
        && isSameLanes(mLanes, newLanes))
      return;

    final boolean wasVisible = mSign != null;
    mSign = sign;
    if (sign == null)
    {
      if (mScaleAnimator != null)
        mScaleAnimator.cancel();
      setVisibility(GONE);
      return;
    }

    mDistance = distance;
    mNextDirection = nextDirection;
    mLanes = newLanes;
    mArrow = getIcon(sign.direction().getTurnRes());
    mNextTurn = nextDirection.containsNextTurn() ? getIcon(nextDirection.getTurnRes()) : null;
    mLaneArrows = new Drawable[mLanes.length];
    for (int i = 0; i < mLanes.length; ++i)
      mLaneArrows[i] = getIcon(isActive(i)                      ? mLanes[i].mActiveLaneWay.mTurnRes
                               : mLanes[i].mLaneWays.length > 0 ? mLanes[i].mLaneWays[0].mTurnRes
                                                                : LaneWay.None.mTurnRes);
    mMain = null;

    setContentDescription(getDescription(sign));
    setVisibility(VISIBLE);
    // Slow at the beginning and fast near the turn.
    final float scale = MIN_SCALE + (1 - MIN_SCALE) * sign.progress() * sign.progress();
    // The next sign starts small, there is nothing to animate.
    if (!wasVisible || scale < mScale - 0.1f)
      setScale(scale);
    else
      animateScale(scale);
    requestLayout();
    invalidate();
  }

  private static boolean isSameLanes(@NonNull LaneInfo[] lhs, @NonNull LaneInfo[] rhs)
  {
    if (lhs.length != rhs.length)
      return false;
    for (int i = 0; i < lhs.length; ++i)
      if (lhs[i].mActiveLaneWay != rhs[i].mActiveLaneWay || !Arrays.equals(lhs[i].mLaneWays, rhs[i].mLaneWays))
        return false;
    return true;
  }

  public boolean hasSign()
  {
    return mSign != null;
  }

  @Nullable
  DirectionSign getSign()
  {
    return mSign;
  }

  /// Bottom of the arrow on the sign in coordinates of the view.
  @NonNull
  PointF getArrowBottom()
  {
    return toView(getArrowX(), mPlate.bottom);
  }

  /// @return Middle of the recommended lanes or null if lanes are unknown.
  @Nullable
  PointF getLaneTop()
  {
    final float x = getActiveLanesX();
    return x < 0 ? null : toView(x, mPlate.bottom + LANES_GAP * mDp);
  }

  @NonNull
  PointF getBottomPoint()
  {
    final float x = getActiveLanesX();
    return x < 0 ? getArrowBottom() : toView(x, mPlate.bottom + (LANES_GAP + LANES_HEIGHT) * mDp);
  }

  @Override
  protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec)
  {
    final int width = MeasureSpec.getSize(widthMeasureSpec);
    layoutText(width);
    final float height = mPlate.bottom + (mLanes.length > 0 ? (LANES_GAP + LANES_HEIGHT) * mDp : 0) + MARGIN * mDp;
    setMeasuredDimension(width, (int) Math.ceil(height * mScale));
  }

  @Override
  protected void onDetachedFromWindow()
  {
    super.onDetachedFromWindow();
    if (mScaleAnimator != null)
      mScaleAnimator.cancel();
  }

  @Override
  protected void onDraw(@NonNull Canvas canvas)
  {
    if (mSign == null || mMain == null)
      return;

    canvas.save();
    canvas.scale(mScale, mScale, getWidth() / 2f, 0);
    drawTabs(canvas, mSign);
    drawPlate(canvas, mSign);
    drawLanes(canvas);
    canvas.restore();
  }

  private void setScale(float scale)
  {
    if (mScaleAnimator != null)
      mScaleAnimator.cancel();
    mScale = scale;
  }

  private void animateScale(float scale)
  {
    if (mScaleAnimator != null)
      mScaleAnimator.cancel();
    mScaleAnimator = ValueAnimator.ofFloat(mScale, scale);
    mScaleAnimator.setDuration(SCALE_DURATION_MS);
    mScaleAnimator.setInterpolator(new LinearInterpolator());
    mScaleAnimator.addUpdateListener(animator -> {
      mScale = (float) animator.getAnimatedValue();
      requestLayout();
      invalidate();
    });
    mScaleAnimator.start();
  }

  private void layoutText(int width)
  {
    if (mSign == null || (mMain != null && mPlate.width() == width - 2 * MARGIN * mDp))
      return;

    final boolean hasTabs = !mSign.exit().isEmpty() || mNextTurn != null;
    mPlate.set(MARGIN * mDp, (MARGIN + (hasTabs ? TAB_HEIGHT : 0)) * mDp, width - MARGIN * mDp, 0);

    final int textWidth = (int) Math.max(1, mPlate.width() - (ARROW_COLUMN + 2 * PADDING) * mDp);
    final boolean hasDestinations = !mSign.destinations().isEmpty();
    final String main = hasDestinations ? TextUtils.join("  ", mSign.destinations()) : mSign.road();
    mMain = makeLayout(main, 26, 2, textWidth);
    mSecondary = hasDestinations && !mSign.road().isEmpty() ? makeLayout(mSign.road(), 17, 1, textWidth) : null;
    mPlate.bottom = mPlate.top + Math.max(getContentHeight(), (ARROW + 34) * mDp) + 2 * PADDING * mDp;
  }

  private float getContentHeight()
  {
    float height = mSign == null || mSign.shields().isEmpty() ? 0 : (SHIELD_HEIGHT + 6) * mDp;
    if (mMain != null && mMain.getText().length() > 0)
      height += mMain.getHeight();
    if (mSecondary != null)
      height += mSecondary.getHeight() + 2 * mDp;
    return height;
  }

  @NonNull
  private StaticLayout makeLayout(@NonNull String text, int sizeDp, int maxLines, int width)
  {
    final TextPaint paint = new TextPaint(mText);
    paint.setColor(Color.WHITE);
    paint.setTextSize(sizeDp * mDp);
    return StaticLayout.Builder.obtain(text, 0, text.length(), paint, width)
        .setAlignment(Layout.Alignment.ALIGN_NORMAL)
        .setIncludePad(false)
        .setMaxLines(maxLines)
        .setEllipsize(TextUtils.TruncateAt.END)
        .build();
  }

  private void drawTabs(@NonNull Canvas canvas, @NonNull DirectionSign sign)
  {
    final float top = MARGIN * mDp;
    // The tab touches the sign.
    final float bottom = mPlate.top + 4 * mDp;
    final boolean isLeft = isArrowLeft();

    if (!sign.exit().isEmpty())
    {
      final String text = getResources().getString(R.string.sign_exit, sign.exit());
      mText.setTextSize(18 * mDp);
      final float width = mText.measureText(text) + 24 * mDp;
      final float left = isLeft ? mPlate.left + 10 * mDp : mPlate.right - 10 * mDp - width;
      mRect.set(left, top, left + width, bottom);
      drawBox(canvas, getColor(sign), Color.WHITE, 6);
      drawText(canvas, text, mRect.centerX(), (top + mPlate.top) / 2, Color.WHITE);
    }

    if (mNextTurn != null)
    {
      final String text = getResources().getString(R.string.sign_then);
      mText.setTextSize(14 * mDp);
      final float icon = 20 * mDp;
      final float width = mText.measureText(text) + icon + 24 * mDp;
      final float left = isLeft ? mPlate.right - 10 * mDp - width : mPlate.left + 10 * mDp;
      mRect.set(left, top, left + width, bottom);
      drawBox(canvas, ASPHALT, 0, 6);
      final float y = (top + mPlate.top) / 2;
      drawText(canvas, text, left + 10 * mDp + mText.measureText(text) / 2, y, Color.WHITE);
      drawIcon(canvas, mNextTurn, mRect.right - 10 * mDp - icon / 2, y, icon, Color.WHITE);
    }
  }

  private void drawPlate(@NonNull Canvas canvas, @NonNull DirectionSign sign)
  {
    mRect.set(mPlate);
    drawBox(canvas, getColor(sign), 0, 10);
    // Real signs have a border at some distance from the edge.
    mRect.inset(4 * mDp, 4 * mDp);
    mPaint.setStyle(Paint.Style.STROKE);
    mPaint.setStrokeWidth((sign.isNear() ? 4 : 2) * mDp);
    mPaint.setColor(sign.isNear() ? GUIDE_COLOR : Color.WHITE);
    canvas.drawRoundRect(mRect, 7 * mDp, 7 * mDp, mPaint);

    final float x = isArrowLeft() ? mPlate.left + (ARROW_COLUMN + PADDING) * mDp : mPlate.left + PADDING * mDp;
    float y = mPlate.centerY() - getContentHeight() / 2;
    if (!sign.shields().isEmpty())
    {
      float left = x;
      for (DirectionSign.Shield shield : sign.shields())
        left += drawShield(canvas, shield, left, y) + 8 * mDp;
      y += (SHIELD_HEIGHT + 6) * mDp;
    }
    for (StaticLayout layout : new StaticLayout[] {mMain, mSecondary})
    {
      if (layout == null || layout.getText().length() == 0)
        continue;
      canvas.save();
      canvas.translate(x, y);
      layout.draw(canvas);
      canvas.restore();
      y += layout.getHeight() + 2 * mDp;
    }

    final float arrowY = mPlate.centerY() - 16 * mDp;
    if (mArrow != null)
      drawIcon(canvas, mArrow, getArrowX(), arrowY, ARROW * mDp, Color.WHITE);
    mText.setTextSize(22 * mDp);
    final float maxWidth = ARROW_COLUMN * mDp;
    final float width = mText.measureText(mDistance);
    if (width > maxWidth)
      mText.setTextSize(22 * mDp * maxWidth / width);
    drawText(canvas, mDistance, getArrowX(), arrowY + (ARROW / 2 + 16) * mDp, Color.WHITE);
  }

  /// @return Width of the shield.
  private float drawShield(@NonNull Canvas canvas, @NonNull DirectionSign.Shield shield, float x, float y)
  {
    final int background = switch (shield.type())
    {
      case NATIONAL_EXPRESSWAY, PROVINCIAL_EXPRESSWAY -> GREEN;
      case NATIONAL_ROAD -> RED;
      case PROVINCIAL_ROAD -> YELLOW;
      case OTHER -> Color.WHITE;
    };
    final boolean isExpressway = background == GREEN;
    final boolean isDarkText = background == YELLOW || background == Color.WHITE;
    final int foreground = isDarkText ? Color.BLACK : Color.WHITE;

    mText.setTextSize((isExpressway ? 16 : 18) * mDp);
    final float width = mText.measureText(shield.text()) + 16 * mDp;
    final float height = SHIELD_HEIGHT * mDp;
    mRect.set(x, y, x + width, y + height);
    drawBox(canvas, background, foreground, 4);

    float textY = y + height / 2;
    if (isExpressway)
    {
      // The strip above the number is red for national and yellow for provincial expressways.
      final float strip = 6 * mDp;
      mPaint.setStyle(Paint.Style.FILL);
      mPaint.setColor(shield.type() == DirectionSign.ShieldType.NATIONAL_EXPRESSWAY ? RED : YELLOW);
      canvas.drawRect(x + 2 * mDp, y + 1.5f * mDp, x + width - 2 * mDp, y + strip, mPaint);
      textY += strip / 2;
    }
    drawText(canvas, shield.text(), x + width / 2, textY, foreground);
    return width;
  }

  private void drawLanes(@NonNull Canvas canvas)
  {
    if (mLanes.length == 0)
      return;

    final float laneWidth = getLaneWidth();
    final float left = getLanesLeft();
    final float top = mPlate.bottom + LANES_GAP * mDp;
    final float bottom = top + LANES_HEIGHT * mDp;
    mRect.set(left, top, left + laneWidth * mLanes.length, bottom);
    drawBox(canvas, ASPHALT, 0, 8);

    for (int i = 0; i < mLanes.length; ++i)
    {
      final float x = left + laneWidth * i;
      if (isActive(i))
      {
        mRect.set(x, top, x + laneWidth, bottom);
        drawBox(canvas, GUIDE_COLOR, 0, 8);
      }
      if (i > 0 && !(isActive(i) && isActive(i - 1)))
      {
        mPaint.setStyle(Paint.Style.STROKE);
        mPaint.setStrokeWidth(2 * mDp);
        mPaint.setColor(Color.WHITE);
        mPaint.setPathEffect(new DashPathEffect(new float[] {8 * mDp, 6 * mDp}, 0));
        canvas.drawLine(x, top, x, bottom, mPaint);
        mPaint.setPathEffect(null);
      }
      drawIcon(canvas, mLaneArrows[i], x + laneWidth / 2, (top + bottom) / 2, Math.min(laneWidth, 42 * mDp),
               isActive(i) ? Color.BLACK : Color.argb(0x80, 0xFF, 0xFF, 0xFF));
    }
  }

  /// Fills |mRect|.
  private void drawBox(@NonNull Canvas canvas, @ColorInt int color, @ColorInt int border, float radiusDp)
  {
    mPaint.setStyle(Paint.Style.FILL);
    mPaint.setColor(color);
    canvas.drawRoundRect(mRect, radiusDp * mDp, radiusDp * mDp, mPaint);
    if (border != 0)
    {
      mPaint.setStyle(Paint.Style.STROKE);
      mPaint.setStrokeWidth(1.5f * mDp);
      mPaint.setColor(border);
      canvas.drawRoundRect(mRect, radiusDp * mDp, radiusDp * mDp, mPaint);
    }
  }

  private void drawText(@NonNull Canvas canvas, @NonNull String text, float centerX, float centerY, @ColorInt int color)
  {
    mText.setColor(color);
    mText.setTextAlign(Paint.Align.CENTER);
    canvas.drawText(text, centerX, centerY - (mText.ascent() + mText.descent()) / 2, mText);
    mText.setTextAlign(Paint.Align.LEFT);
  }

  private static void drawIcon(@NonNull Canvas canvas, @NonNull Drawable icon, float centerX, float centerY, float size,
                               @ColorInt int color)
  {
    final int half = (int) (size / 2);
    icon.setBounds((int) centerX - half, (int) centerY - half, (int) centerX + half, (int) centerY + half);
    icon.setTint(color);
    icon.draw(canvas);
  }

  @NonNull
  private Drawable getIcon(@DrawableRes int res)
  {
    return Objects.requireNonNull(AppCompatResources.getDrawable(getContext(), res)).mutate();
  }

  @ColorInt
  private static int getColor(@NonNull DirectionSign sign)
  {
    return sign.style() == DirectionSign.Style.EXPRESSWAY ? GREEN : BLUE;
  }

  private boolean isActive(int lane)
  {
    return mLanes[lane].mActiveLaneWay != LaneWay.None;
  }

  private boolean isArrowLeft()
  {
    return mSign != null && switch (mSign.direction())
    {
      case TURN_LEFT, TURN_SHARP_LEFT, TURN_SLIGHT_LEFT, U_TURN_LEFT, EXIT_HIGHWAY_TO_LEFT -> true;
      default -> false;
    };
  }

  private float getArrowX()
  {
    final float offset = (PADDING / 2 + ARROW_COLUMN / 2) * mDp;
    return isArrowLeft() ? mPlate.left + offset : mPlate.right - offset;
  }

  private float getLaneWidth()
  {
    return Math.min(LANE_WIDTH * mDp, mPlate.width() / Math.max(1, mLanes.length));
  }

  /// Recommended lanes are under the arrow if there is enough space.
  private float getLanesLeft()
  {
    final float width = getLaneWidth() * mLanes.length;
    final float middle = getActiveLanesMiddle();
    if (middle < 0)
      return mPlate.centerX() - width / 2;
    return Math.max(mPlate.left, Math.min(mPlate.right - width, getArrowX() - middle * getLaneWidth()));
  }

  private float getActiveLanesX()
  {
    final float middle = getActiveLanesMiddle();
    return middle < 0 ? -1 : getLanesLeft() + middle * getLaneWidth();
  }

  /// @return Position in lanes, for example 0.5 is the middle of the first lane. -1 if there are no recommended lanes.
  private float getActiveLanesMiddle()
  {
    float sum = 0;
    int count = 0;
    for (int i = 0; i < mLanes.length; ++i)
    {
      if (isActive(i))
      {
        sum += i + 0.5f;
        ++count;
      }
    }
    return count == 0 ? -1 : sum / count;
  }

  @NonNull
  private PointF toView(float x, float y)
  {
    final float center = getWidth() / 2f;
    return new PointF(center + (x - center) * mScale, y * mScale);
  }

  @NonNull
  private String getDescription(@NonNull DirectionSign sign)
  {
    final StringBuilder res = new StringBuilder(mDistance);
    if (!sign.exit().isEmpty())
      res.append(", ").append(getResources().getString(R.string.sign_exit, sign.exit()));
    for (DirectionSign.Shield shield : sign.shields())
      res.append(", ").append(shield.text());
    for (String destination : sign.destinations())
      res.append(", ").append(destination);
    if (!sign.road().isEmpty())
      res.append(", ").append(sign.road());
    return res.toString();
  }
}
