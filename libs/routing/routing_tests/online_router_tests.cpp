#include "testing/testing.hpp"

#include "routing/checkpoints.hpp"
#include "routing/online_router.hpp"
#include "routing/turns.hpp"

#include "geometry/mercator.hpp"

#include <string>
#include <vector>

namespace online_router_tests
{
using namespace routing;
using namespace routing::online_router;

// Two steps: 111 m to the north by Main Street and then 111 m to the east by Second Street.
std::string const kRoute = R"({"code":"Ok","routes":[{"legs":[{
  "annotation":{"duration":[5,5,20],"maxspeed":[{"speed":50,"unit":"km/h"},{"unknown":true},{"speed":30,"unit":"mph"}]},
  "steps":[
   {"name":"Main Street Long; Main Street","driving_side":"right","duration":10,"geometry":"????o]?o]","distance":0,
    "maneuver":{"type":"depart"},"intersections":[{"geometry_index":0,"classes":["toll","motorway"]}]},
   {"name":"Second Street","driving_side":"right","duration":20,"geometry":"GEOM2",
    "maneuver":{"type":"turn","modifier":"right"},"intersections":[{"geometry_index":2,"lanes":[
      {"indications":["straight"],"valid":false},{"indications":["straight","right"],"valid":true,"valid_indication":"right"}]}]},
   {"name":"","duration":0,"geometry":"","maneuver":{"type":"arrive"}}]}]}]})";

std::string Encode(std::vector<std::pair<int, int>> const & points)
{
  std::string res;
  int prev[2] = {0, 0};
  for (auto const & [lat, lon] : points)
  {
    int const values[2] = {lat, lon};
    for (int i = 0; i < 2; ++i)
    {
      int const diff = values[i] - prev[i];
      uint32_t v = diff < 0 ? ~(static_cast<uint32_t>(diff) << 1) : static_cast<uint32_t>(diff) << 1;
      for (; v >= 0x20; v >>= 5)
        res += static_cast<char>((0x20 | (v & 0x1f)) + 63);
      res += static_cast<char>(v + 63);
      prev[i] = values[i];
    }
  }
  return res;
}

std::string EscapeJson(std::string const & s)
{
  std::string res;
  for (char const c : s)
  {
    if (c == '\\')
      res += '\\';
    res += c;
  }
  return res;
}

std::string GetRouteJson()
{
  std::string res = kRoute;
  auto const replace = [&res](std::string const & from, std::string const & to)
  { res.replace(res.find(from), from.size(), EscapeJson(to)); };
  replace("????o]?o]", Encode({{0, 0}, {500, 0}, {1000, 0}}));
  replace("GEOM2", Encode({{1000, 0}, {1000, 1000}}));
  return res;
}

UNIT_TEST(OnlineRouter_DecodePolyline)
{
  auto const points = DecodePolyline(Encode({{38500000, -120200000}, {-40700000, 120950000}}));
  TEST_EQUAL(points.size(), 2, ());
  TEST_ALMOST_EQUAL_ABS(mercator::ToLatLon(points[0]).m_lat, 38.5, 1.0E-6, ());
  TEST_ALMOST_EQUAL_ABS(mercator::ToLatLon(points[0]).m_lon, -120.2, 1.0E-6, ());
  TEST_ALMOST_EQUAL_ABS(mercator::ToLatLon(points[1]).m_lat, -40.7, 1.0E-6, ());
  TEST(DecodePolyline("_").empty(), ("Truncated data"));
}

UNIT_TEST(OnlineRouter_ParseCarRoute)
{
  Checkpoints const checkpoints(mercator::FromLatLon(0.0, 0.0), mercator::FromLatLon(0.001, 0.001));
  auto const routes = ParseRoutes(GetRouteJson(), checkpoints, VehicleType::Car);
  TEST_EQUAL(routes.size(), 1, ());

  auto const & route = routes[0];
  TEST(route.IsValid(), ());
  TEST_EQUAL(route.GetSubrouteCount(), 1, ());

  auto const & segments = route.GetRouteSegments();
  // The first segment connects the start with the road.
  TEST_EQUAL(segments.size(), 4, ());
  TEST_EQUAL(route.GetPoly().GetSize(), segments.size() + 1, ());
  TEST_ALMOST_EQUAL_ABS(route.GetTotalTimeSec(), 30.0, 0.1, ());
  TEST_ALMOST_EQUAL_ABS(segments.back().GetDistFromBeginningMeters(), 222.0, 2.0, ());

  TEST_EQUAL(segments[1].GetRoadNameInfo().m_name, "Main Street", ());
  TEST_EQUAL(segments[1].GetSpeedLimit().GetSpeed(), 50, ());
  TEST(!segments[2].GetSpeedLimit().IsValid(), ());
  TEST(segments[3].GetSpeedLimit().GetUnits() == measurement_utils::Units::Imperial, ());
  TEST(segments[1].GetRoadTypes().Has(RoutingOptions::Option::Toll), ());
  TEST(!segments[3].GetRoadTypes().Has(RoutingOptions::Option::Toll), ());

  auto const & turn = segments[2].GetTurn();
  TEST_EQUAL(turn.m_turn, turns::CarDirection::TurnRight, ());
  TEST_EQUAL(turn.m_index, 3, ());
  TEST_EQUAL(turn.m_lanes.size(), 2, ());
  TEST_EQUAL(turn.m_lanes[0].recommendedWay, turns::lanes::LaneWay::None, ());
  TEST_EQUAL(turn.m_lanes[1].recommendedWay, turns::lanes::LaneWay::Right, ());
  TEST_EQUAL(segments[3].GetTurn().m_turn, turns::CarDirection::ReachedYourDestination, ());
}

UNIT_TEST(OnlineRouter_ParsePedestrianRoute)
{
  Checkpoints const checkpoints(mercator::FromLatLon(0.0, 0.0), mercator::FromLatLon(0.001, 0.001));
  auto const routes = ParseRoutes(GetRouteJson(), checkpoints, VehicleType::Pedestrian);
  TEST_EQUAL(routes.size(), 1, ());
  auto const & segments = routes[0].GetRouteSegments();
  TEST_EQUAL(segments[2].GetTurn().m_pedestrianTurn, turns::PedestrianDirection::TurnRight, ());
  TEST(segments.back().GetTurn().IsTurnReachedYourDestination(), ());
}

UNIT_TEST(OnlineRouter_PassedCheckpoints)
{
  Checkpoints checkpoints(
      {mercator::FromLatLon(-1.0, 0.0), mercator::FromLatLon(0.0, 0.0), mercator::FromLatLon(0.001, 0.001)});
  TEST(ParseRoutes(GetRouteJson(), checkpoints, VehicleType::Car).empty(), ("One leg for two subroutes"));

  checkpoints.PassNextPoint();
  auto const routes = ParseRoutes(GetRouteJson(), checkpoints, VehicleType::Car);
  TEST_EQUAL(routes.size(), 1, ());
  TEST_EQUAL(routes[0].GetSubrouteCount(), 2, ());
  TEST_EQUAL(routes[0].GetCurrentSubrouteIdx(), 1, ());

  auto const url = MakeOsrmUrl("https://example.com/route/v1", checkpoints, VehicleType::Bicycle, 0);
  TEST(url.starts_with("https://example.com/route/v1/cycling/0,0;"), (url));
}

UNIT_TEST(OnlineRouter_BadResponse)
{
  Checkpoints const checkpoints(mercator::FromLatLon(0.0, 0.0), mercator::FromLatLon(0.001, 0.001));
  for (std::string const json : {"", "<html>", "[]", "{}", R"({"routes":[{}]})", R"({"routes":[{"legs":[{}]}]})"})
    TEST(ParseRoutes(json, checkpoints, VehicleType::Car).empty(), (json));
}

UNIT_TEST(OnlineRouter_ValhallaRequest)
{
  Checkpoints const checkpoints(mercator::FromLatLon(1.0, 2.0), mercator::FromLatLon(3.0, 4.0));
  auto const request =
      MakeValhallaRequest(checkpoints, m2::PointD(1.0, 0.0), VehicleType::Car, RoutePreference::AvoidTolls, 2);
  TEST(request.find("\"use_tolls\":0") != std::string::npos, (request));
  TEST(request.find("\"heading\":90") != std::string::npos, (request));
  TEST(request.find("\"alternates\":2") != std::string::npos, (request));
}
UNIT_TEST(OnlineRouter_ParseSigns)
{
  struct Sign
  {
    std::string m_destinations, m_ref, m_names;
  };
  for (auto const & sign :
       {Sign{"G4, G15: 宝安, 福田", "G4;G15", "宝安; 福田"}, Sign{"S15", "S15", ""}, Sign{"黄埔立交", "", "黄埔立交"},
        Sign{"2nd Avenue", "", "2nd Avenue"}, Sign{"none|none|none|4", "4", ""},
        Sign{"4: 西區 Western District, 九龍(東) Kowloon (E), 西區, 九龍（東）", "4", "西區; 九龍（東）"},
        Sign{"I 80 East: San Jose, San Jose Airport", "I 80 East", "San Jose; San Jose Airport"}})
  {
    std::string json = GetRouteJson();
    std::string const name = R"("name":"Second Street")";
    json.replace(json.find(name), name.size(),
                 name + R"(,"exits":"53A","destinations":")" + sign.m_destinations + "\"");

    Checkpoints const checkpoints(mercator::FromLatLon(0.0, 0.0), mercator::FromLatLon(0.001, 0.001));
    auto routes = ParseRoutes(json, checkpoints, VehicleType::Car);
    TEST_EQUAL(routes.size(), 1, ());

    RouteSegment::RoadNameInfo info;
    routes[0].GetNextTurnStreetName(info);
    TEST_EQUAL(info.m_junction_ref, "53A", ());
    TEST_EQUAL(info.m_destination_ref, sign.m_ref, ());
    TEST_EQUAL(info.m_destination, sign.m_names, ());

    routes[0].GetCurrentStreetName(info);
    TEST(info.m_highwayClass == ftypes::HighwayClass::Motorway, ());

    // The turn is the end of Main Street.
    std::vector<m2::PointD> points;
    size_t const turnIdx = routes[0].GetGuidePoints(points);
    TEST_LESS(turnIdx + 1, points.size(), ());
    TEST(AlmostEqualAbs(points[turnIdx], mercator::FromLatLon(0.001, 0.0), 1.0E-7), ());
    TEST_ALMOST_EQUAL_ABS(mercator::DistanceOnEarth(points[turnIdx], points.back()), 60.0, 1.0, ());
  }
}
UNIT_TEST(OnlineRouter_Lanes)
{
  std::vector<m2::PointD> const points = {mercator::FromLatLon(0.0, 0.0), mercator::FromLatLon(0.001, 0.0),
                                          mercator::FromLatLon(0.001, -0.001)};
  std::string const request = MakeLanesRequest(points);
  TEST(request.find("\"" + EscapeJson(Encode({{0, 0}, {1000, 0}, {1000, -1000}})) + "\"") != std::string::npos,
       (request));

  auto const lanes = ParseLanes(R"({"edges":[
    {"lane_count":3,"traversability":"forward","use":"ramp","road_class":"trunk","begin_shape_index":0,"end_shape_index":1},
    {"lane_count":2,"traversability":"both","use":"road","road_class":"primary","begin_shape_index":1,"end_shape_index":2},
    {"lane_count":9,"begin_shape_index":2,"end_shape_index":7}]})",
                                points.size());
  TEST_EQUAL(lanes.size(), 2, ());
  TEST_EQUAL(lanes[0].m_forward, 3, ());
  TEST(lanes[0].m_isOneWay && lanes[0].m_isLink, ());
  TEST_EQUAL(lanes[1].m_forward, 2, ());
  TEST(!lanes[1].m_isOneWay && !lanes[1].m_isLink, ());
  TEST(lanes[1].m_highwayClass == ftypes::HighwayClass::Primary, ());
  TEST(ParseLanes("{}", 3).empty() && ParseLanes("error", 3).empty(), ());
}
}  // namespace online_router_tests
