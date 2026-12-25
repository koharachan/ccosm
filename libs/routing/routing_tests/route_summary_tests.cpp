#include "testing/testing.hpp"

#include "routing/route.hpp"
#include "routing/route_summary.hpp"

#include <vector>

namespace route_summary_tests
{
using namespace routing;

RouteSummary Make(double timeSec, double distanceM, bool hasTolls = false, bool hasMotorways = false)
{
  RouteSummary res;
  res.m_timeSec = timeSec;
  res.m_distanceM = distanceM;
  res.m_hasTolls = hasTolls;
  res.m_hasMotorways = hasMotorways;
  return res;
}

UNIT_TEST(RouteLabels_FirstIsRecommended)
{
  std::vector<RouteSummary> routes = {Make(1000, 1000)};
  AssignRouteLabels(routes);
  TEST_EQUAL(routes[0].m_label, RouteLabel::Recommended, ());
}

UNIT_TEST(RouteLabels_FastestAndShortest)
{
  std::vector<RouteSummary> routes = {Make(1000, 10000), Make(800, 12000), Make(1300, 8000), Make(1200, 11000)};
  AssignRouteLabels(routes);
  TEST_EQUAL(routes[0].m_label, RouteLabel::Recommended, ());
  TEST_EQUAL(routes[1].m_label, RouteLabel::Fastest, ());
  TEST_EQUAL(routes[2].m_label, RouteLabel::Shortest, ());
  TEST_EQUAL(routes[3].m_label, RouteLabel::Alternative, ());
}

UNIT_TEST(RouteLabels_InvisibleDifferenceIsIgnored)
{
  std::vector<RouteSummary> routes = {Make(1000, 10000), Make(970, 9950)};
  AssignRouteLabels(routes);
  TEST_EQUAL(routes[1].m_label, RouteLabel::Alternative, ());
}

UNIT_TEST(RouteLabels_RoadKinds)
{
  std::vector<RouteSummary> routes = {Make(1000, 10000), Make(900, 12000), Make(1300, 8000)};
  routes[1].m_kind = RouteKind::BigRoads;
  routes[2].m_kind = RouteKind::SmallRoads;
  AssignRouteLabels(routes);
  TEST_EQUAL(routes[0].m_label, RouteLabel::Recommended, ());
  TEST_EQUAL(routes[1].m_label, RouteLabel::BigRoads, ());
  TEST_EQUAL(routes[2].m_label, RouteLabel::SmallRoads, ());
}

UNIT_TEST(RouteLabels_RoadTypes)
{
  std::vector<RouteSummary> routes = {Make(1000, 10000, true, true), Make(1100, 11000, false, true),
                                      Make(1200, 12000, true, false)};
  AssignRouteLabels(routes);
  TEST_EQUAL(routes[1].m_label, RouteLabel::NoTolls, ());
  TEST_EQUAL(routes[2].m_label, RouteLabel::NoMotorways, ());
}

UNIT_TEST(RouteSummary_Ascent)
{
  std::vector<geometry::PointWithAltitude> const points = {
      {{0, 0}, 10}, {{0, 0.001}, 30}, {{0, 0.002}, 20}, {{0, 0.003}, 25}};

  std::vector<RouteSegment> segments;
  for (size_t i = 1; i < points.size(); ++i)
    segments.emplace_back(Segment(0, 0, static_cast<uint32_t>(i - 1), true), turns::TurnItem(), points[i],
                          RouteSegment::RoadNameInfo(), false /* onRoundabout */);
  for (size_t i = 0; i < segments.size(); ++i)
  {
    segments[i].SetDistancesAndTime(100.0 * (i + 1), 0.001 * (i + 1), 60.0 * (i + 1));
    segments[i].SetRoadTypes(RoutingOptions(i == 1 ? RoutingOptions::Option::Toll : 0, VehicleType::Car));
  }

  Route route("test");
  route.SetRouteSegments(std::move(segments));
  route.SetSubroutes(std::vector<Route::SubrouteAttrs>{{points.front(), points.back(), 0, 3}});

  auto const summary = MakeRouteSummary(route);
  TEST_EQUAL(summary.m_timeSec, 180.0, ());
  TEST_EQUAL(summary.m_distanceM, 300.0, ());
  TEST(summary.m_hasAscent, ());
  TEST_EQUAL(summary.m_ascentM, 25, ());
  TEST(summary.m_hasTolls, ());
  TEST(!summary.m_hasMotorways, ());
}
}  // namespace route_summary_tests
