#include "routing/route_summary.hpp"

#include "base/assert.hpp"

#include <algorithm>
#include <cmath>

namespace routing
{
RouteSummary MakeRouteSummary(RouteBase const & route)
{
  RouteSummary res;
  res.m_kind = route.GetKind();
  auto const & segments = route.GetRouteSegments();
  if (segments.empty())
    return res;

  res.m_timeSec = route.GetTotalTimeSec();
  res.m_distanceM = segments.back().GetDistFromBeginningMeters();

  for (auto const & s : segments)
  {
    res.m_hasTolls |= s.GetRoadTypes().Has(RoutingOptions::Option::Toll);
    res.m_hasMotorways |= s.GetRoadTypes().Has(RoutingOptions::Option::Motorway);
  }

  if (route.HaveAltitudes())
  {
    geometry::Altitudes altitudes;
    route.GetAltitudes(altitudes);
    res.m_hasAscent = true;
    for (size_t i = 1; i < altitudes.size(); ++i)
      if (altitudes[i] > altitudes[i - 1])
        res.m_ascentM += altitudes[i] - altitudes[i - 1];
  }

  return res;
}

void AssignRouteLabels(std::vector<RouteSummary> & routes)
{
  // The difference should be visible in the cards.
  double constexpr kMinTimeDiffSec = 60.0;
  double constexpr kMinDistanceDiffM = 100.0;

  for (size_t i = 0; i < routes.size(); ++i)
  {
    auto & route = routes[i];
    if (route.m_kind != RouteKind::Usual)
    {
      route.m_label = route.m_kind == RouteKind::BigRoads ? RouteLabel::BigRoads : RouteLabel::SmallRoads;
      continue;
    }

    if (i == 0)
    {
      route.m_label = RouteLabel::Recommended;
      continue;
    }

    auto const allOthers = [&routes, i](auto && fn)
    {
      for (size_t j = 0; j < routes.size(); ++j)
        if (j != i && !fn(routes[j]))
          return false;
      return true;
    };

    if (allOthers([&](auto const & r) { return route.m_timeSec + kMinTimeDiffSec <= r.m_timeSec; }))
      route.m_label = RouteLabel::Fastest;
    else if (allOthers([&](auto const & r) { return route.m_distanceM + kMinDistanceDiffM <= r.m_distanceM; }))
      route.m_label = RouteLabel::Shortest;
    else if (!route.m_hasTolls && allOthers([](auto const & r) { return r.m_hasTolls; }))
      route.m_label = RouteLabel::NoTolls;
    else if (!route.m_hasMotorways && allOthers([](auto const & r) { return r.m_hasMotorways; }))
      route.m_label = RouteLabel::NoMotorways;
    else
      route.m_label = RouteLabel::Alternative;
  }
}

std::string DebugPrint(RouteLabel label)
{
  switch (label)
  {
  case RouteLabel::Recommended: return "Recommended";
  case RouteLabel::Fastest: return "Fastest";
  case RouteLabel::Shortest: return "Shortest";
  case RouteLabel::NoTolls: return "NoTolls";
  case RouteLabel::NoMotorways: return "NoMotorways";
  case RouteLabel::Alternative: return "Alternative";
  case RouteLabel::BigRoads: return "BigRoads";
  case RouteLabel::SmallRoads: return "SmallRoads";
  }
  UNREACHABLE();
}
}  // namespace routing
