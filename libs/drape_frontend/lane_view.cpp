#include "drape_frontend/lane_view.hpp"

#include "drape_frontend/map_shape.hpp"
#include "drape_frontend/render_state_extension.hpp"
#include "drape_frontend/shape_view_params.hpp"

#include "shaders/program_manager.hpp"

#include "drape/glsl_func.hpp"
#include "drape/glsl_types.hpp"

#include "indexer/map_style.hpp"
#include "indexer/map_style_reader.hpp"

#include <algorithm>
#include <array>
#include <cmath>

namespace df
{
namespace
{
double constexpr kBehindM = 60.0;
double constexpr kAheadM = 800.0;
double constexpr kFadeM = 120.0;
double constexpr kRebuildM = 40.0;
double constexpr kMaxDistanceToRoadM = 30.0;

double constexpr kBandM = 450.0;
double constexpr kBandStepM = 3.0;
double constexpr kBandHalfWidthM = LaneGeometry::kLaneWidthM * 0.42;

double constexpr kMarkingHalfWidthM = 0.09;
double constexpr kCurbWidthM = 0.35;
double constexpr kDashM = 4.0;
double constexpr kDashPeriodM = 12.0;
double constexpr kSolidBeforeTurnM = 30.0;

double constexpr kCompassRadiusM = 5.2;

glsl::vec4 MakeColor(uint32_t rgb, float alpha = 1.0f)
{
  return {((rgb >> 16) & 0xFF) / 255.0f, ((rgb >> 8) & 0xFF) / 255.0f, (rgb & 0xFF) / 255.0f, alpha};
}

glsl::vec4 WithAlpha(glsl::vec4 color, double alpha)
{
  color.w *= static_cast<float>(alpha);
  return color;
}

struct Stroke
{
  double m_x1, m_y1, m_x2, m_y2;
};
using Glyph = std::vector<Stroke>;

// From the north clockwise. Strokes are in the unit square with y directed up.
std::array<Glyph, 4> const kChineseGlyphs = {{
    {{.05, .62, .35, .62},
     {.35, .95, .35, .08},
     {.05, .22, .35, .34},
     {.62, .95, .62, .15},
     {.62, .15, .92, .15},
     {.92, .15, .92, .32},
     {.62, .5, .9, .66}},
    {{.12, .82, .88, .82},
     {.42, .97, .22, .5},
     {.22, .5, .85, .5},
     {.53, .68, .53, .06},
     {.53, .06, .43, .12},
     {.3, .34, .15, .14},
     {.72, .34, .9, .14}},
    {{.1, .82, .9, .82},
     {.5, .98, .5, .66},
     {.15, .66, .85, .66},
     {.15, .66, .15, .04},
     {.85, .66, .85, .04},
     {.36, .58, .42, .46},
     {.64, .58, .58, .46},
     {.3, .42, .7, .42},
     {.28, .26, .72, .26},
     {.5, .42, .5, .06}},
    {{.06, .9, .94, .9},
     {.14, .66, .86, .66},
     {.14, .66, .14, .06},
     {.86, .66, .86, .06},
     {.14, .1, .86, .1},
     {.38, .9, .38, .5},
     {.38, .5, .28, .3},
     {.62, .9, .62, .4},
     {.62, .4, .84, .4}},
}};
std::array<Glyph, 4> const kLatinGlyphs = {{
    {{.2, .05, .2, .95}, {.2, .95, .8, .05}, {.8, .05, .8, .95}},
    {{.25, .05, .25, .95}, {.25, .95, .8, .95}, {.25, .5, .7, .5}, {.25, .05, .8, .05}},
    {{.8, .92, .25, .92}, {.25, .92, .25, .52}, {.25, .52, .78, .48}, {.78, .48, .78, .07}, {.78, .07, .2, .07}},
    {{.05, .95, .28, .05}, {.28, .05, .5, .7}, {.5, .7, .72, .05}, {.72, .05, .95, .95}},
}};

// Models are in meters: x is to the right, y is forward and z is down.
class MeshBuilder
{
public:
  /// Box with different rectangles at the bottom and at the top.
  MeshBuilder & AddBox(m2::RectD const & bottom, double bottomZ, m2::RectD const & top, double topZ)
  {
    std::array<glsl::vec3, 8> p;
    for (size_t i = 0; i < 8; ++i)
    {
      auto const & rect = i < 4 ? bottom : top;
      p[i] = glsl::vec3((i % 4 == 1 || i % 4 == 2) ? rect.maxX() : rect.minX(), i % 4 >= 2 ? rect.maxY() : rect.minY(),
                        -(i < 4 ? bottomZ : topZ));
    }
    glsl::vec3 center(0.0f, 0.0f, 0.0f);
    for (auto const & point : p)
      center += point / 8.0f;

    size_t constexpr kFaces[5][4] = {{4, 5, 6, 7}, {0, 1, 5, 4}, {1, 2, 6, 5}, {2, 3, 7, 6}, {3, 0, 4, 7}};
    for (auto const & face : kFaces)
    {
      AddTriangle(p[face[0]], p[face[1]], p[face[2]], center);
      AddTriangle(p[face[0]], p[face[2]], p[face[3]], center);
    }
    return *this;
  }

  Arrow3d::PreloadedData Build()
  {
    Arrow3d::PreloadedData res;
    res.m_meshData = Arrow3d::PreloadedMeshData{};
    res.m_meshData->m_normals = dp::MeshObject::GenerateNormalsForTriangles(m_positions, 3 /* componentsCount */);
    res.m_meshData->m_positions = std::move(m_positions);
    return res;
  }

private:
  void AddTriangle(glsl::vec3 const & a, glsl::vec3 b, glsl::vec3 c, glsl::vec3 const & center)
  {
    if (glsl::dot(glsl::cross(b - a, c - a), a - center) < 0.0f)
      std::swap(b, c);
    for (auto const & p : {a, b, c})
      m_positions.insert(m_positions.end(), {p.x, p.y, p.z});
  }

  std::vector<float> m_positions;
};

Arrow3d::PreloadedData MakeCarBody()
{
  return MeshBuilder()
      .AddBox({-0.92, -2.25, 0.92, 2.2}, 0.2, {-0.95, -2.35, 0.95, 2.3}, 0.65)
      .AddBox({-0.95, -2.35, 0.95, 2.3}, 0.65, {-0.86, -2.2, 0.86, 2.0}, 0.92)
      .AddBox({-0.68, -1.4, 0.68, 0.25}, 1.42, {-0.62, -1.3, 0.62, 0.15}, 1.5)
      .Build();
}

Arrow3d::PreloadedData MakeCarGlass()
{
  return MeshBuilder().AddBox({-0.84, -2.0, 0.84, 1.05}, 0.92, {-0.68, -1.4, 0.68, 0.25}, 1.42).Build();
}

Arrow3d::PreloadedData MakeCarLights()
{
  return MeshBuilder()
      .AddBox({-0.92, -2.42, -0.45, -2.25}, 0.62, {-0.9, -2.4, -0.45, -2.2}, 0.82)
      .AddBox({0.45, -2.42, 0.92, -2.25}, 0.62, {0.45, -2.4, 0.9, -2.2}, 0.82)
      .Build();
}
}  // namespace

LaneView::LaneView() : m_state(CreateRenderState(gpu::Program::Transit, DepthLayer::GeometryLayer))
{
  m_state.SetDepthTestEnabled(false);
}

void LaneView::SetRoad(std::shared_ptr<LaneRoad const> const & road)
{
  SetVisible(false);
  m_source = road;
  m_road.reset();
  m_geometry.reset();
  m_distanceM = -1.0;
  if (!road)
    return;
  // The number of vertices depends on the language.
  if (m_isChinese != road->m_isChinese)
    m_compass.reset();
  m_geometry = std::make_unique<LaneGeometry>(*road);
  if (!m_geometry->IsValid())
    m_geometry.reset();
  m_isLeftHandTraffic = road->m_isLeftHandTraffic;
  m_isChinese = road->m_isChinese;
}

std::optional<LaneGeometry::Pose> LaneView::UpdatePosition(m2::PointD const & position)
{
  if (!m_geometry)
    return {};
  m_distanceM = m_geometry->Project(position, m_distanceM, kMaxDistanceToRoadM);
  if (m_distanceM < 0.0)
    return {};
  m_pose = m_geometry->GetPredictedPose(m_distanceM);
  return m_pose;
}

double LaneView::GetLaneWidth() const
{
  return m_geometry && m_distanceM >= 0.0 ? m_geometry->GetMercatorInMeter(m_distanceM) * LaneGeometry::kLaneWidthM
                                          : 0.0;
}

double LaneView::GetFade(double distanceM) const
{
  return std::clamp((m_beginM + kBehindM + kAheadM - distanceM) / kFadeM, 0.0, 1.0);
}

void LaneView::AddTriangle(Vertices & vertices, m2::PointD const & a, m2::PointD const & b, m2::PointD const & c,
                           glsl::vec4 const & colorA, glsl::vec4 const & colorB, glsl::vec4 const & colorC) const
{
  auto const add = [&](m2::PointD const & point, glsl::vec4 const & color)
  {
    auto const local = MapShape::ConvertToLocal(point, m_pivot, kShapeCoordScalar);
    vertices.m_positions.insert(vertices.m_positions.end(),
                                {static_cast<float>(local.x), static_cast<float>(local.y), 0.0f});
    vertices.m_normals.insert(vertices.m_normals.end(), {0.0f, 0.0f, 0.0f, 0.0f});
    vertices.m_colors.insert(vertices.m_colors.end(), {color.x, color.y, color.z, color.w});
  };
  add(a, colorA);
  // All triangles have the same orientation.
  if (m2::CrossProduct(b - a, c - a) < 0.0)
  {
    add(b, colorB);
    add(c, colorC);
  }
  else
  {
    add(c, colorC);
    add(b, colorB);
  }
}

void LaneView::AddQuad(Vertices & vertices, m2::PointD const & a, m2::PointD const & b, m2::PointD const & c,
                       m2::PointD const & d, glsl::vec4 const & colorAB, glsl::vec4 const & colorCD) const
{
  AddTriangle(vertices, a, b, c, colorAB, colorAB, colorCD);
  AddTriangle(vertices, b, d, c, colorAB, colorCD, colorCD);
}

template <typename LeftFn, typename RightFn, typename ColorFn>
void LaneView::AddRibbon(Vertices & vertices, double beginM, double endM, double stepM, LeftFn const & left,
                         RightFn const & right, ColorFn const & color) const
{
  if (endM <= beginM)
    return;
  auto const count = static_cast<size_t>(std::ceil((endM - beginM) / stepM));
  m2::PointD prevLeft, prevRight;
  glsl::vec4 prevColor;
  for (size_t i = 0; i <= count; ++i)
  {
    double const d = beginM + (endM - beginM) * i / count;
    auto const l = m_geometry->GetPose(d, left).m_position;
    auto const r = m_geometry->GetPose(d, right).m_position;
    auto const c = color(d);
    if (i > 0)
      AddQuad(vertices, prevLeft, prevRight, l, r, prevColor, c);
    prevLeft = l;
    prevRight = r;
    prevColor = c;
  }
}

void LaneView::AddArrow(Vertices & vertices, double distanceM, double offsetM, uint8_t arrow,
                        glsl::vec4 const & color) const
{
  // Local coordinates are in meters: x is to the right and y is forward.
  auto const toMap = [&](double x, double y)
  { return m_geometry->GetPose(distanceM + y, [&](double) { return offsetM + x; }).m_position; };
  auto const addLine = [&](m2::PointD const & from, m2::PointD const & to, double halfWidth)
  {
    m2::PointD const side = LaneGeometry::ToRight((to - from).Normalize()) * halfWidth;
    m2::PointD const p[4] = {from - side, from + side, to - side, to + side};
    AddQuad(vertices, toMap(p[0].x, p[0].y), toMap(p[1].x, p[1].y), toMap(p[2].x, p[2].y), toMap(p[3].x, p[3].y), color,
            color);
  };
  auto const addHead = [&](m2::PointD const & center, m2::PointD const & direction)
  {
    m2::PointD const side = LaneGeometry::ToRight(direction) * 0.5;
    m2::PointD const tip = center + direction * 1.3;
    m2::PointD const l = center - side;
    m2::PointD const r = center + side;
    AddTriangle(vertices, toMap(l.x, l.y), toMap(r.x, r.y), toMap(tip.x, tip.y), color, color, color);
  };

  double constexpr kHalfWidth = 0.13;
  addLine({0.0, 0.0}, {0.0, 2.6}, kHalfWidth);
  if (arrow & LaneRoad::Through)
  {
    addLine({0.0, 2.6}, {0.0, 4.2}, kHalfWidth);
    addHead({0.0, 4.2}, {0.0, 1.0});
  }
  for (double const side : {-1.0, 1.0})
  {
    if (arrow & (side < 0.0 ? LaneRoad::Left : LaneRoad::Right))
    {
      addLine({0.0, 2.5}, {side * 0.45, 3.0}, kHalfWidth * 1.4);
      m2::PointD const tip(side * 1.25, 3.0);
      AddTriangle(vertices, toMap(side * 0.45, 2.2), toMap(side * 0.45, 3.8), toMap(tip.x, tip.y), color, color, color);
    }
    if (arrow & (side < 0.0 ? LaneRoad::SlightLeft : LaneRoad::SlightRight))
    {
      m2::PointD const direction = m2::PointD(side * 0.45, 1.0).Normalize();
      m2::PointD const end = m2::PointD(0.0, 2.5) + direction * 1.4;
      addLine({0.0, 2.5}, end, kHalfWidth);
      addHead(end, direction);
    }
    if (arrow & (side < 0.0 ? LaneRoad::UTurnLeft : LaneRoad::UTurnRight))
    {
      addLine({0.0, 2.6}, {side * 0.4, 3.1}, kHalfWidth);
      addLine({side * 0.4, 3.1}, {side * 0.8, 2.6}, kHalfWidth);
      addLine({side * 0.8, 2.6}, {side * 0.8, 2.0}, kHalfWidth);
      addHead({side * 0.8, 2.0}, {0.0, -1.0});
    }
  }
}

void LaneView::AddMarkings(Vertices & vertices, bool isDark) const
{
  auto const white = MakeColor(isDark ? 0xD5DCEB : 0xFFFFFF, 0.95f);
  auto const center = m_isLeftHandTraffic ? white : MakeColor(0xFFC83D, 0.95f);
  auto const curb = MakeColor(isDark ? 0x8C96B5 : 0xEEF2F8);
  auto const & sections = m_geometry->GetSections();

  // Junctions split the road into parts with markings.
  std::vector<std::pair<double, double>> parts;
  double begin = m_beginM;
  for (auto const & bend : m_geometry->GetBends())
  {
    if (!bend.m_isJunction || bend.m_endM <= m_beginM)
      continue;
    if (bend.m_beginM >= m_endM)
      break;
    if (bend.m_beginM > begin)
      parts.emplace_back(begin, bend.m_beginM);
    begin = std::max(begin, bend.m_endM);
  }
  if (begin < m_endM)
    parts.emplace_back(begin, m_endM);

  for (auto const & [partBegin, partEnd] : parts)
  {
    auto const addLine = [&](double from, double to, auto const & offset, double halfWidth, glsl::vec4 const & color)
    {
      AddRibbon(vertices, from, to, 6.0, [&](double d) { return offset(d) - halfWidth; }, [&](double d)
      { return offset(d) + halfWidth; }, [&](double d) { return WithAlpha(color, GetFade(d)); });
    };

    addLine(partBegin, partEnd, [this](double d) { return m_geometry->GetOffsets(d).m_left - kCurbWidthM / 2.0; },
            kCurbWidthM / 2.0, curb);
    addLine(partBegin, partEnd, [this](double d) { return m_geometry->GetOffsets(d).m_right + kCurbWidthM / 2.0; },
            kCurbWidthM / 2.0, curb);

    bool const isTurnAhead = partEnd < m_endM;
    for (size_t i = m_geometry->GetSectionIndex(partBegin); i < sections.size(); ++i)
    {
      auto const & section = sections[i];
      double const sectionBegin = i == 0 ? 0.0 : sections[i - 1].m_endM + m_geometry->GetTransitionM(i - 1);
      double const sectionEnd = section.m_endM - m_geometry->GetTransitionM(i);
      double const from = std::max(partBegin, sectionBegin);
      double const to = std::min(partEnd, sectionEnd);
      if (from >= partEnd)
        break;
      if (to <= from)
        continue;

      bool const isLast = isTurnAhead && to == partEnd;
      double const solidFrom = isLast && !section.m_arrows.empty() ? std::max(from, to - kSolidBeforeTurnM) : to;
      size_t const lanes = section.m_forward + section.m_backward;
      double const left = m_geometry->GetLaneOffset(section, 0) -
                          (m_isLeftHandTraffic ? 0.0 : section.m_backward * LaneGeometry::kLaneWidthM);
      for (size_t lane = 1; lane < lanes; ++lane)
      {
        double const offset = left + lane * LaneGeometry::kLaneWidthM;
        auto const constant = [offset](double) { return offset; };
        if (section.m_backward > 0 && lane == (m_isLeftHandTraffic ? section.m_forward : section.m_backward))
        {
          for (double const shift : {-0.18, 0.18})
            addLine(from, to, [&](double) { return offset + shift; }, kMarkingHalfWidthM, center);
          continue;
        }
        for (double d = std::floor(from / kDashPeriodM) * kDashPeriodM; d < solidFrom; d += kDashPeriodM)
          addLine(std::max(d, from), std::min(d + kDashM, solidFrom), constant, kMarkingHalfWidthM, white);
        addLine(solidFrom, to, constant, kMarkingHalfWidthM, white);
      }

      if (section.m_arrows.empty())
        continue;
      double const arrowsEnd = std::min(section.m_endM, partEnd);
      if (arrowsEnd > to + 2.0 * LaneGeometry::kLaneWidthM * 6.0)
        continue;
      for (double const beforeEnd : {10.0, 45.0})
      {
        double const d = to - beforeEnd;
        if (d < from || d > m_endM - kFadeM)
          continue;
        for (size_t lane = 0; lane < section.m_arrows.size(); ++lane)
          if (section.m_arrows[lane] != 0)
            AddArrow(vertices, d, m_geometry->GetLaneOffset(section, lane) + LaneGeometry::kLaneWidthM / 2.0,
                     section.m_arrows[lane], white);
      }
    }
  }

  // Direction of the turn on the route.
  auto const chevron = MakeColor(0xFFFFFF, 0.9f);
  for (auto const & bend : m_geometry->GetBends())
  {
    if (!bend.m_isJunction || bend.m_beginM < m_beginM || bend.m_endM > m_endM)
      continue;
    auto const point = [this](double d, double offset)
    {
      auto const pose = m_geometry->GetPredictedPose(d);
      double const meter = m_geometry->GetMercatorInMeter(d);
      return pose.m_position + LaneGeometry::ToRight(pose.m_direction) * (offset * meter);
    };
    for (double d = bend.m_beginM; d <= bend.m_endM + 6.0 && d + 2.0 < m_endM; d += 4.0)
      for (double const side : {-0.9, 0.9})
        AddQuad(vertices, point(d, side), point(d + 0.7, side), point(d + 1.0, 0.0), point(d + 1.7, 0.0), chevron,
                chevron);
  }
}

void LaneView::Build(ref_ptr<dp::GraphicsContext> context, bool isDark)
{
  m_isDark = isDark;
  m_pivot = m_pose.m_position;
  m_beginM = std::max(m_distanceM - kBehindM, 0.0);
  m_endM = std::min(m_beginM + kBehindM + kAheadM, m_geometry->GetLengthM());

  Vertices road;
  auto const surface = MakeColor(isDark ? 0x2B3346 : 0x8391A8);
  auto const wash = MakeColor(isDark ? 0x1FA08A : 0x3FC9A0, isDark ? 0.4f : 0.35f);
  auto const left = [this](double d) { return m_geometry->GetOffsets(d).m_left; };
  auto const right = [this](double d) { return m_geometry->GetOffsets(d).m_right; };
  auto const forwardLeft = [this](double d) { return m_geometry->GetOffsets(d).m_forwardLeft; };
  auto const forwardRight = [this](double d) { return m_geometry->GetOffsets(d).m_forwardRight; };
  AddRibbon(road, m_beginM, m_endM, 3.0, left, right, [&](double d) { return WithAlpha(surface, GetFade(d)); });
  AddRibbon(road, m_beginM, m_endM, 3.0, forwardLeft, forwardRight,
            [&](double d) { return WithAlpha(wash, GetFade(d)); });
  m_road.reset();
  UpdateMesh(context, m_road, std::move(road), "LaneViewRoad");

  Vertices markings;
  AddMarkings(markings, isDark);
  m_markings.reset();
  UpdateMesh(context, m_markings, std::move(markings), "LaneViewMarkings");
}

LaneView::Vertices LaneView::MakeBand(bool isDark) const
{
  Vertices res;
  auto const nearColor = MakeColor(isDark ? 0x7CF5D6 : 0x2FE0A0);
  auto const farColor = MakeColor(isDark ? 0x35B98A : 0x12B877);
  // The number of vertices doesn't depend on the position.
  auto constexpr kCount = static_cast<size_t>(kBandM / kBandStepM);
  double const length = m_geometry->GetLengthM();
  double const meter = m_geometry->GetMercatorInMeter(m_distanceM);
  m2::PointD prevLeft, prevRight;
  glsl::vec4 prevColor;
  for (size_t i = 0; i <= kCount; ++i)
  {
    double const d = std::min(m_distanceM + i * kBandStepM, std::min(length, m_endM));
    auto const pose = m_geometry->GetPredictedPose(d);
    m2::PointD const side = LaneGeometry::ToRight(pose.m_direction) * (kBandHalfWidthM * meter);
    float const t = std::min(1.0f, static_cast<float>(i * kBandStepM / 80.0));
    double const fade = std::min(1.0, (kCount - i) * kBandStepM / kFadeM);
    auto const color = WithAlpha(nearColor * (1.0f - t) + farColor * t, 0.92 * fade);
    m2::PointD const left = pose.m_position - side;
    m2::PointD const right = pose.m_position + side;
    if (i > 0)
      AddQuad(res, prevLeft, prevRight, left, right, prevColor, color);
    prevLeft = left;
    prevRight = right;
    prevColor = color;
  }
  return res;
}

LaneView::Vertices LaneView::MakeCompass(ScreenBase const & screen, bool isDark) const
{
  Vertices res;
  double const meter = m_geometry->GetMercatorInMeter(m_distanceM);
  auto const & center = m_pose.m_position;
  double const radius = kCompassRadiusM * meter;

  size_t constexpr kParts = 72;
  auto const ring = MakeColor(isDark ? 0x8FE9FF : 0x1C8FD6, 0.9f);
  auto const disk = MakeColor(isDark ? 0x8FE9FF : 0xFFFFFF, 0.12f);
  for (size_t i = 0; i < kParts; ++i)
  {
    auto const direction = [&](size_t part)
    {
      double const angle = 2.0 * math::pi * part / kParts;
      return m2::PointD(std::sin(angle), std::cos(angle));
    };
    auto const from = direction(i);
    auto const to = direction(i + 1);
    AddTriangle(res, center, center + from * radius, center + to * radius, disk, disk, disk);
    AddQuad(res, center + from * radius, center + from * (radius * 1.03), center + to * radius,
            center + to * (radius * 1.03), ring, ring);
  }

  // Letters are always directed to the top of the screen and compensate the perspective.
  m2::PointD const top = (screen.PtoG(screen.GtoP(center) + m2::PointD(0.0, -100.0)) - center).Normalize();
  m2::PointD const right = LaneGeometry::ToRight(top);
  double const width = 1.7 * meter;
  double const height = (screen.isPerspective() ? 2.7 : 1.7) * meter;
  std::array<m2::PointD, 4> const directions = {{{0.0, 1.0}, {1.0, 0.0}, {0.0, -1.0}, {-1.0, 0.0}}};
  auto const & glyphs = m_isChinese ? kChineseGlyphs : kLatinGlyphs;
  auto const toMap = [&](size_t i, double x, double y)
  { return center + directions[i] * (radius * 1.12) + right * ((x - 0.5) * width) + top * ((y - 0.5) * height); };
  for (bool const isOutline : {true, false})
  {
    double const halfWidth = isOutline ? 0.12 : 0.055;
    for (size_t i = 0; i < glyphs.size(); ++i)
    {
      auto const color =
          isOutline ? MakeColor(i == 0 ? 0xFFFFFF : 0x10141F) : (i == 0 ? MakeColor(0xE8342E) : MakeColor(0xFFFFFF));
      for (auto const & stroke : glyphs[i])
      {
        m2::PointD const from(stroke.m_x1, stroke.m_y1);
        m2::PointD const to(stroke.m_x2, stroke.m_y2);
        m2::PointD const along = (to - from).Normalize() * halfWidth;
        m2::PointD const side = LaneGeometry::ToRight(along);
        m2::PointD const p[4] = {from - along - side, from - along + side, to + along - side, to + along + side};
        AddQuad(res, toMap(i, p[0].x, p[0].y), toMap(i, p[1].x, p[1].y), toMap(i, p[2].x, p[2].y),
                toMap(i, p[3].x, p[3].y), color, color);
      }
    }
  }
  return res;
}

void LaneView::UpdateMesh(ref_ptr<dp::GraphicsContext> context, drape_ptr<dp::MeshObject> & mesh, Vertices && vertices,
                          char const * name) const
{
  if (vertices.m_positions.empty())
    return;
  if (mesh && mesh->IsInitialized())
  {
    mesh->UpdateBuffer(context, 0, vertices.m_positions);
    mesh->UpdateBuffer(context, 2, vertices.m_colors);
    return;
  }
  mesh = make_unique_dp<dp::MeshObject>(context, dp::MeshObject::DrawPrimitive::Triangles, name);
  mesh->SetBuffer(0, std::move(vertices.m_positions), sizeof(float) * 3);
  mesh->SetAttribute("a_position", 0, 0 /* offset */, 3);
  mesh->SetBuffer(1, std::move(vertices.m_normals), sizeof(float) * 4);
  mesh->SetAttribute("a_normal", 1, 0 /* offset */, 4);
  mesh->SetBuffer(2, std::move(vertices.m_colors), sizeof(float) * 4);
  mesh->SetAttribute("a_color", 2, 0 /* offset */, 4);
}

void LaneView::RenderMesh(ref_ptr<dp::GraphicsContext> context, ref_ptr<gpu::ProgramManager> mng,
                          ScreenBase const & screen, FrameValues const & frameValues, dp::MeshObject & mesh) const
{
  gpu::TransitProgramParams params;
  frameValues.SetTo(params);
  math::Matrix<float, 4, 4> const mv = screen.GetModelView(m_pivot, kShapeCoordScalar);
  params.m_modelView = glsl::make_mat4(mv.m_data);
  mesh.Render(context, mng->GetProgram(gpu::Program::Transit), m_state, mng->GetParamsSetter(), params);
}

void LaneView::Render(ref_ptr<dp::GraphicsContext> context, ref_ptr<gpu::ProgramManager> mng, ScreenBase const & screen,
                      FrameValues const & frameValues)
{
  if (!m_geometry || m_distanceM < 0.0)
    return;

  bool const isDark = MapStyleIsDark(GetStyleReader().GetCurrentStyle());
  double const currentBeginM = std::max(m_distanceM - kBehindM, 0.0);
  if (!m_road || m_isDark != isDark || std::abs(currentBeginM - m_beginM) > kRebuildM)
    Build(context, isDark);

  UpdateMesh(context, m_band, MakeBand(isDark), "LaneViewBand");
  for (auto * mesh : {&m_road, &m_band, &m_markings})
    if (*mesh)
      RenderMesh(context, mng, screen, frameValues, **mesh);
}

void LaneView::RenderCar(ref_ptr<dp::GraphicsContext> context, ref_ptr<gpu::ProgramManager> mng,
                         ScreenBase const & screen, FrameValues const & frameValues, bool isObsolete)
{
  if (!m_geometry || m_distanceM < 0.0 || !m_road)
    return;
  UpdateMesh(context, m_compass, MakeCompass(screen, m_isDark), "LaneViewCompass");
  RenderMesh(context, mng, screen, frameValues, *m_compass);

  if (!m_carBody)
  {
    m_carBody = make_unique_dp<Arrow3d>(context, nullptr, MakeCarBody());
    m_carGlass = make_unique_dp<Arrow3d>(context, nullptr, MakeCarGlass());
    m_carLights = make_unique_dp<Arrow3d>(context, nullptr, MakeCarLights());
    m_carGlass->SetColor(dp::Color(28, 38, 56));
    m_carLights->SetColor(dp::Color(255, 40, 40));
  }
  m_carBody->SetColor(isObsolete ? dp::Color(150, 155, 165) : dp::Color(250, 252, 255));
  double const meter = m_geometry->GetMercatorInMeter(m_distanceM) / screen.GetScale();
  for (auto * mesh : {&m_carBody, &m_carGlass, &m_carLights})
  {
    (*mesh)->SetPosition(m_pose.m_position);
    (*mesh)->SetAzimuth(std::atan2(m_pose.m_direction.x, m_pose.m_direction.y));
    (*mesh)->SetUnitSizeInPixels(meter);
    (*mesh)->Render(context, mng, screen, true /* routingMode */);
  }
}

void LaneView::SetVisible(bool isVisible)
{
  if (m_source)
    m_source->m_isVisible = isVisible;
}

void LaneView::ClearContextDependentResources()
{
  m_road.reset();
  m_band.reset();
  m_markings.reset();
  m_compass.reset();
  m_carBody.reset();
  m_carGlass.reset();
  m_carLights.reset();
}
}  // namespace df
