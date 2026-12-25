#pragma once

#include "routing/lanes/lane_info.hpp"
#include "routing/route.hpp"
#include "routing/turns.hpp"

#include <cstdint>
#include <vector>

namespace routing::turns::lanes
{
/// Part of a route where lanes don't change.
struct LaneSection
{
  /// Distance from the beginning of the route to the end of the section.
  double m_endM = 0.0;
  uint8_t m_forward = 1;
  uint8_t m_backward = 0;
  /// True if the number of lanes is from the map and isn't guessed from the class of the road.
  bool m_isCountKnown = false;
  /// Lanes from left to right, empty if arrows aren't known.
  LanesInfo m_arrows;
  /// Maneuver at the end of the section.
  CarDirection m_turn = CarDirection::None;
  /// Index from the left of the forward lane where the car most likely is. It is a guess, not a measurement.
  uint8_t m_predictedLane = 0;
};

/// Adds lanes from another source to the known arrows.
RouteSegment::RoadLanes MergeRoadLanes(RouteSegment::RoadLanes const & withArrows,
                                       RouteSegment::RoadLanes const & withCount);

/// Splits a car route into sections and predicts the lane for each of them.
std::vector<LaneSection> BuildLaneSections(std::vector<RouteSegment> const & segments, bool isLeftHandTraffic);

/// Distance to the right from the line of the road to the left border of the forward lanes, in lanes.
/// The line is in the middle of a one-way road and between the directions of a two-way road.
double GetForwardLanesOffset(uint8_t forward, uint8_t backward, bool isLeftHandTraffic);
}  // namespace routing::turns::lanes
