#pragma once

#include "geometry/point2d.hpp"

#include <atomic>
#include <cstdint>
#include <vector>

namespace df
{
/// Road of the route for the lane-level view.
struct LaneRoad
{
  enum Arrow : uint8_t
  {
    Through = 1 << 0,
    Left = 1 << 1,
    Right = 1 << 2,
    SlightLeft = 1 << 3,
    SlightRight = 1 << 4,
    UTurnLeft = 1 << 5,
    UTurnRight = 1 << 6
  };

  struct Section
  {
    /// Distance from the beginning of the route.
    double m_endM = 0.0;
    uint8_t m_forward = 1;
    uint8_t m_backward = 0;
    /// Index from the left. It is a prediction, the real lane isn't known.
    uint8_t m_predictedLane = 0;
    /// Masks of |Arrow| from left to right, empty if they aren't known.
    std::vector<uint8_t> m_arrows;
  };

  /// Mercator points of the route.
  std::vector<m2::PointD> m_points;
  std::vector<Section> m_sections;
  bool m_isLeftHandTraffic = false;
  bool m_isChinese = false;

  /// The renderer sets it when lanes are visible.
  mutable std::atomic<bool> m_isVisible{false};
};

/// Calculates positions of lanes along the route. Distances are in meters, offsets are to the right from the route.
/// Sharp bends are replaced with curves for every offset, so lanes don't intersect each other at junctions.
class LaneGeometry
{
public:
  static double constexpr kLaneWidthM = 3.5;

  struct Pose
  {
    m2::PointD m_position;   // mercator
    m2::PointD m_direction;  // unit vector
  };

  /// Borders of the road and the predicted lane.
  struct Offsets
  {
    double m_left = 0.0;
    double m_right = 0.0;
    double m_forwardLeft = 0.0;
    double m_forwardRight = 0.0;
    double m_predicted = 0.0;
  };

  /// Part of the route with a bend.
  struct Bend
  {
    double m_beginM = 0.0;
    double m_endM = 0.0;
    /// There are no markings inside of a junction.
    bool m_isJunction = false;
  };

  static m2::PointD ToRight(m2::PointD const & direction) { return {direction.y, -direction.x}; }

  explicit LaneGeometry(LaneRoad const & road);

  bool IsValid() const { return m_distances.size() > 1 && !m_sections.empty(); }
  double GetLengthM() const { return m_distances.back(); }
  std::vector<LaneRoad::Section> const & GetSections() const { return m_sections; }
  std::vector<Bend> const & GetBends() const { return m_bends; }

  Offsets GetOffsets(double distanceM) const;
  size_t GetSectionIndex(double distanceM) const;
  /// Constant offset of the left border of the |lane| inside of the section.
  double GetLaneOffset(LaneRoad::Section const & section, size_t lane) const;
  /// Half of the length where lanes of the section become lanes of the next one.
  double GetTransitionM(size_t sectionIdx) const;

  /// |offset| is called with a distance and returns an offset to the right.
  template <typename OffsetFn>
  Pose GetPose(double distanceM, OffsetFn const & offset) const
  {
    if (Bend const * bend = FindBend(distanceM))
      return Interpolate(*bend, distanceM, offset(bend->m_beginM), offset(bend->m_endM));
    return GetStraightPose(distanceM, offset(distanceM));
  }

  Pose GetPredictedPose(double distanceM) const;

  /// Distance of the closest point of the route. Points near |hintM| are checked first.
  /// @return negative value if the route is farther than |maxDistanceM|.
  double Project(m2::PointD const & point, double hintM, double maxDistanceM) const;

  double GetMercatorInMeter(double distanceM) const;

private:
  Bend const * FindBend(double distanceM) const;
  size_t GetSegment(double distanceM) const;
  Pose GetStraightPose(double distanceM, double offsetM) const;
  Pose Interpolate(Bend const & bend, double distanceM, double beginOffsetM, double endOffsetM) const;
  Offsets GetSectionOffsets(LaneRoad::Section const & section) const;
  void FindBends();

  std::vector<m2::PointD> m_points;
  std::vector<double> m_distances;
  std::vector<LaneRoad::Section> m_sections;
  std::vector<Bend> m_bends;
  bool const m_isLeftHandTraffic;
};
}  // namespace df
