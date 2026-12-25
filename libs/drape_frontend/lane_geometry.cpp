#include "drape_frontend/lane_geometry.hpp"

#include "geometry/mercator.hpp"

#include "base/math.hpp"

#include <algorithm>
#include <cmath>

namespace df
{
namespace
{
double constexpr kMinBendRad = 2.0 * math::pi / 180.0;
double constexpr kJunctionBendRad = 30.0 * math::pi / 180.0;
double constexpr kMaxTransitionM = 20.0;

double GetAngle(m2::PointD const & from, m2::PointD const & to)
{
  return std::abs(std::atan2(m2::CrossProduct(from, to), m2::DotProduct(from, to)));
}

double Mix(double l, double r, double t)
{
  return l + (r - l) * t;
}
}  // namespace

LaneGeometry::LaneGeometry(LaneRoad const & road) : m_isLeftHandTraffic(road.m_isLeftHandTraffic)
{
  for (auto const & point : road.m_points)
  {
    double const length = m_points.empty() ? 0.0 : mercator::DistanceOnEarth(m_points.back(), point);
    if (!m_points.empty() && length < 0.01)
      continue;
    m_distances.push_back(m_distances.empty() ? 0.0 : m_distances.back() + length);
    m_points.push_back(point);
  }

  m_sections = road.m_sections;
  if (!IsValid())
    return;

  // Lengths of the route may be calculated with elevations.
  double const scale = m_sections.back().m_endM > 0.0 ? GetLengthM() / m_sections.back().m_endM : 1.0;
  for (auto & section : m_sections)
    section.m_endM *= scale;
  FindBends();
}

void LaneGeometry::FindBends()
{
  for (size_t i = 1; i + 1 < m_points.size(); ++i)
  {
    double const angle = GetAngle(m_points[i] - m_points[i - 1], m_points[i + 1] - m_points[i]);
    if (angle < kMinBendRad)
      continue;

    double const distance = m_distances[i];
    size_t const section = GetSectionIndex(distance);
    double width = 0.0;
    for (size_t j = section; j < std::min(section + 2, m_sections.size()); ++j)
      width = std::max(width, (m_sections[j].m_forward + m_sections[j].m_backward) * kLaneWidthM);

    bool const isJunction = angle > kJunctionBendRad;
    double const radius = isJunction ? std::clamp(width / 2.0 + 4.0, 7.0, 18.0) : 10.0;
    Bend bend{std::max(distance - radius, 0.0), std::min(distance + radius, GetLengthM()), isJunction};
    if (!m_bends.empty() && m_bends.back().m_endM > bend.m_beginM)
    {
      auto & prev = m_bends.back();
      // Several points of the same turn.
      double const prevCenter = (prev.m_beginM + prev.m_endM) / 2.0;
      if ((isJunction || prev.m_isJunction) && distance - prevCenter < 12.0)
      {
        prev.m_endM = std::max(bend.m_endM, prev.m_endM);
        prev.m_isJunction = true;
        continue;
      }
      double const middle = std::clamp((prev.m_endM + bend.m_beginM) / 2.0, prevCenter, distance);
      prev.m_endM = middle;
      bend.m_beginM = middle;
    }
    m_bends.push_back(bend);
  }
}

size_t LaneGeometry::GetSectionIndex(double distanceM) const
{
  auto const it = std::lower_bound(m_sections.begin(), m_sections.end(), distanceM,
                                   [](LaneRoad::Section const & section, double d) { return section.m_endM < d; });
  return std::min(static_cast<size_t>(it - m_sections.begin()), m_sections.size() - 1);
}

double LaneGeometry::GetLaneOffset(LaneRoad::Section const & section, size_t lane) const
{
  double first = 0.0;
  if (section.m_backward == 0)
    first = -section.m_forward / 2.0;
  else if (m_isLeftHandTraffic)
    first = -section.m_forward;
  return (first + lane) * kLaneWidthM;
}

LaneGeometry::Offsets LaneGeometry::GetSectionOffsets(LaneRoad::Section const & section) const
{
  Offsets res;
  res.m_forwardLeft = GetLaneOffset(section, 0);
  res.m_forwardRight = GetLaneOffset(section, section.m_forward);
  res.m_left = res.m_forwardLeft;
  res.m_right = res.m_forwardRight;
  (m_isLeftHandTraffic ? res.m_right : res.m_left) +=
      (m_isLeftHandTraffic ? 1.0 : -1.0) * section.m_backward * kLaneWidthM;
  res.m_predicted = GetLaneOffset(section, section.m_predictedLane) + kLaneWidthM / 2.0;
  return res;
}

double LaneGeometry::GetTransitionM(size_t sectionIdx) const
{
  if (sectionIdx + 1 >= m_sections.size())
    return 0.0;
  double const end = m_sections[sectionIdx].m_endM;
  if (Bend const * bend = FindBend(end); bend && bend->m_isJunction)
    return 0.0;
  double const begin = sectionIdx == 0 ? 0.0 : m_sections[sectionIdx - 1].m_endM;
  double const nextEnd = m_sections[sectionIdx + 1].m_endM;
  return std::min({kMaxTransitionM, (end - begin) / 2.0, (nextEnd - end) / 2.0});
}

LaneGeometry::Offsets LaneGeometry::GetOffsets(double distanceM) const
{
  size_t const idx = GetSectionIndex(distanceM);
  auto const current = GetSectionOffsets(m_sections[idx]);

  auto const mix = [distanceM](Offsets const & l, Offsets const & r, double centerM, double halfM)
  {
    double t = std::clamp((distanceM - centerM + halfM) / (2.0 * halfM), 0.0, 1.0);
    t = t * t * (3.0 - 2.0 * t);
    return Offsets{Mix(l.m_left, r.m_left, t), Mix(l.m_right, r.m_right, t), Mix(l.m_forwardLeft, r.m_forwardLeft, t),
                   Mix(l.m_forwardRight, r.m_forwardRight, t), Mix(l.m_predicted, r.m_predicted, t)};
  };

  if (idx > 0)
  {
    double const half = GetTransitionM(idx - 1);
    double const begin = m_sections[idx - 1].m_endM;
    if (half > 0.0 && distanceM < begin + half)
      return mix(GetSectionOffsets(m_sections[idx - 1]), current, begin, half);
  }
  double const half = GetTransitionM(idx);
  double const end = m_sections[idx].m_endM;
  if (half > 0.0 && distanceM > end - half)
    return mix(current, GetSectionOffsets(m_sections[idx + 1]), end, half);
  return current;
}

LaneGeometry::Bend const * LaneGeometry::FindBend(double distanceM) const
{
  auto const it = std::upper_bound(m_bends.begin(), m_bends.end(), distanceM,
                                   [](double d, Bend const & bend) { return d < bend.m_endM; });
  return it != m_bends.end() && it->m_beginM < distanceM ? &*it : nullptr;
}

size_t LaneGeometry::GetSegment(double distanceM) const
{
  auto const it = std::upper_bound(m_distances.begin(), m_distances.end(), distanceM);
  auto const idx = static_cast<size_t>(it - m_distances.begin());
  return std::clamp<size_t>(idx, 1, m_distances.size() - 1) - 1;
}

double LaneGeometry::GetMercatorInMeter(double distanceM) const
{
  size_t const i = GetSegment(distanceM);
  return m_points[i].Length(m_points[i + 1]) / (m_distances[i + 1] - m_distances[i]);
}

LaneGeometry::Pose LaneGeometry::GetStraightPose(double distanceM, double offsetM) const
{
  size_t const i = GetSegment(distanceM);
  double const length = m_distances[i + 1] - m_distances[i];
  double const t = std::clamp((distanceM - m_distances[i]) / length, 0.0, 1.0);
  m2::PointD const vector = m_points[i + 1] - m_points[i];
  m2::PointD const direction = vector.Normalize();
  return {m_points[i] + vector * t + LaneGeometry::ToRight(direction) * (offsetM * vector.Length() / length),
          direction};
}

LaneGeometry::Pose LaneGeometry::Interpolate(Bend const & bend, double distanceM, double beginOffsetM,
                                             double endOffsetM) const
{
  double constexpr kEps = 1.0E-3;
  auto const begin = GetStraightPose(bend.m_beginM, beginOffsetM);
  auto const end = GetStraightPose(bend.m_endM - kEps, endOffsetM);
  double const chord = begin.m_position.Length(end.m_position);
  double const t = std::clamp((distanceM - bend.m_beginM) / (bend.m_endM - bend.m_beginM), 0.0, 1.0);
  double const t2 = t * t;
  double const t3 = t2 * t;
  m2::PointD const position = begin.m_position * (2 * t3 - 3 * t2 + 1) +
                              begin.m_direction * (chord * (t3 - 2 * t2 + t)) + end.m_position * (3 * t2 - 2 * t3) +
                              end.m_direction * (chord * (t3 - t2));
  m2::PointD const tangent = begin.m_position * (6 * t2 - 6 * t) + begin.m_direction * (chord * (3 * t2 - 4 * t + 1)) +
                             end.m_position * (6 * t - 6 * t2) + end.m_direction * (chord * (3 * t2 - 2 * t));
  return {position, tangent.IsAlmostZero() ? begin.m_direction : tangent.Normalize()};
}

LaneGeometry::Pose LaneGeometry::GetPredictedPose(double distanceM) const
{
  return GetPose(distanceM, [this](double d) { return GetOffsets(d).m_predicted; });
}

double LaneGeometry::Project(m2::PointD const & point, double hintM, double maxDistanceM) const
{
  auto const find = [&](size_t first, size_t last)
  {
    double best = maxDistanceM;
    double res = -1.0;
    for (size_t i = first; i < last; ++i)
    {
      m2::PointD const vector = m_points[i + 1] - m_points[i];
      double const t = std::clamp(m2::DotProduct(point - m_points[i], vector) / vector.SquaredLength(), 0.0, 1.0);
      double const distance = mercator::DistanceOnEarth(point, m_points[i] + vector * t);
      if (distance < best)
      {
        best = distance;
        res = Mix(m_distances[i], m_distances[i + 1], t);
      }
    }
    return res;
  };

  if (hintM >= 0.0)
  {
    double const res = find(GetSegment(hintM - 50.0), GetSegment(hintM + 300.0) + 1);
    if (res >= 0.0)
      return res;
  }
  return find(0, m_points.size() - 1);
}
}  // namespace df
