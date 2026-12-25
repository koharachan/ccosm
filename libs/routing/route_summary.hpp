#pragma once

#include "routing/route.hpp"

#include <cstddef>
#include <cstdint>
#include <string>
#include <vector>

namespace routing
{
/// Short description of a route among the alternatives. Values are mirrored in Java.
enum class RouteLabel : uint8_t
{
  Recommended = 0,
  Fastest = 1,
  Shortest = 2,
  NoTolls = 3,
  NoMotorways = 4,
  /// Nothing special, should be shown by its number.
  Alternative = 5,
  BigRoads = 6,
  SmallRoads = 7,
};

/// Data for a route card.
struct RouteSummary
{
  double m_timeSec = 0.0;
  double m_distanceM = 0.0;
  uint32_t m_ascentM = 0;
  /// False if there is no elevation data for the whole route.
  bool m_hasAscent = false;
  /// Negative if unknown.
  int m_trafficLights = 0;
  bool m_hasTolls = false;
  bool m_hasMotorways = false;
  RouteKind m_kind = RouteKind::Usual;
  RouteLabel m_label = RouteLabel::Alternative;
};

/// Fills everything except of |m_trafficLights| and |m_label|.
RouteSummary MakeRouteSummary(RouteBase const & route);

/// Routes built to follow the big or small roads are always labeled so. Otherwise, the first route is the
/// recommended one, and the others are labeled by a feature which
/// distinguishes them from all of the rest routes.
void AssignRouteLabels(std::vector<RouteSummary> & routes);

std::string DebugPrint(RouteLabel label);
}  // namespace routing
