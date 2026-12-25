#include "routing/online_router.hpp"

#include "routing/checkpoints.hpp"
#include "routing/lanes/lane_info.hpp"
#include "routing/router_delegate.hpp"
#include "routing/segment.hpp"
#include "routing/turns.hpp"

#include "routing_common/num_mwm_id.hpp"

#include "platform/http_client.hpp"
#include "platform/online_mode.hpp"
#include "platform/settings.hpp"

#include "geometry/mercator.hpp"
#include "geometry/point_with_altitude.hpp"

#include "base/logging.hpp"
#include "base/math.hpp"
#include "base/string_utils.hpp"

#include "cppjansson/cppjansson.hpp"

#include <algorithm>
#include <chrono>
#include <cmath>
#include <functional>
#include <mutex>
#include <optional>
#include <string_view>
#include <thread>

namespace routing
{
namespace
{
using namespace turns;

std::string_view constexpr kUrlKey = "OnlineRouterUrl";
std::string_view constexpr kOsrmPath = "/route/v1";

double constexpr kTimeoutSec = 15.0;
// The driver can't wait for a long time when the route is lost.
double constexpr kRebuildTimeoutSec = 6.0;
size_t constexpr kMaxRoutes = 4;
uint32_t constexpr kAlternatives = 2;

bool IsOsrm(std::string const & url)
{
  return url.find(kOsrmPath) != std::string::npos;
}

double Bearing(m2::PointD const & direction)
{
  double const res = math::RadToDeg(atan2(direction.x, direction.y));
  return res < 0.0 ? res + 360.0 : res;
}

std::string Coord(double v)
{
  return strings::to_string_dac(v, 6);
}

/// The public server allows one request per second.
bool WaitForPublicServer(RouterDelegate const & delegate)
{
  using Clock = std::chrono::steady_clock;
  static std::mutex mutex;
  static Clock::time_point next;

  Clock::time_point time;
  {
    std::lock_guard const lock(mutex);
    time = std::max(next, Clock::now());
    next = time + std::chrono::milliseconds(1100);
  }
  while (Clock::now() < time)
  {
    if (delegate.IsCancelled())
      return false;
    std::this_thread::sleep_for(std::chrono::milliseconds(50));
  }
  return !delegate.IsCancelled();
}

/// @return HTTP code or a negative value if the server isn't available.
int Request(std::string const & url, std::string const & body, double timeoutSec, RouterDelegate const & delegate,
            std::string & response)
{
  if (url.starts_with(OnlineRouter::kDefaultUrl) && !WaitForPublicServer(delegate))
    return platform::HttpClient::kNoError;

  platform::HttpClient request(url);
  request.SetTimeout(timeoutSec);
  request.SetRawHeader("User-Agent", platform::kOnlineUserAgent);
  if (!body.empty())
    request.SetBodyData(body, "application/json");
  if (!request.RunHttpRequest())
    return platform::HttpClient::kNoError;
  response = request.ServerResponse();
  return request.ErrorCode();
}

// Json helpers. Unknown or absent values are not errors.
std::string_view GetString(json_t const * json, char const * key)
{
  char const * res = json_string_value(json_object_get(json, key));
  return res ? std::string_view(res) : std::string_view();
}

double GetNumber(json_t const * json, char const * key, double def = 0.0)
{
  json_t const * value = json_object_get(json, key);
  return json_is_number(value) ? json_number_value(value) : def;
}

template <class Fn>
void ForEach(json_t const * array, Fn && fn)
{
  for (size_t i = 0; i < json_array_size(array); ++i)
    fn(json_array_get(array, i));
}

/// Several names of the same road are joined, for example "彌敦道 Nathan Road; 彌敦道".
std::string GetRoadName(std::string_view names)
{
  auto const parts = strings::Tokenize(names, ";");
  if (parts.empty())
    return {};
  std::string_view const first = parts.front();
  std::string res(first);
  for (std::string_view name : parts)
  {
    strings::Trim(name);
    if (!name.empty() && name.size() < res.size() && first.find(name) != std::string_view::npos)
      res = name;
  }
  strings::Trim(res);
  return res;
}

/// Signs above lanes are separated by '|' and may be "none".
std::vector<std::string> SplitSign(std::string_view list)
{
  std::vector<std::string> res;
  strings::Tokenize(list, ",|", [&res](std::string_view item)
  {
    strings::Trim(item);
    if (!item.empty() && item != "none" && std::find(res.begin(), res.end(), item) == res.end())
      res.emplace_back(item);
  });
  return res;
}

/// Removes "中區 Central" if there is also "中區".
void RemoveTranslated(std::vector<std::string> & names)
{
  auto const normalize = [](std::string s)
  {
    for (auto const & [from, to] : {std::pair{"（", "("}, {"）", ")"}})
      for (size_t pos = 0; (pos = s.find(from, pos)) != std::string::npos;)
        s.replace(pos, std::string_view(from).size(), to);
    return s;
  };
  std::vector<std::string> normalized;
  for (auto const & name : names)
    normalized.push_back(normalize(name));

  std::erase_if(names, [&](std::string const & name)
  {
    std::string const full = normalize(name);
    return std::any_of(normalized.begin(), normalized.end(), [&full](std::string const & s)
    {
      if (s.size() >= full.size() || !full.starts_with(s) || strings::IsASCIIString(s))
        return false;
      char const next = full[s.size()];
      return next == ' ' || (next >= 'A' && next <= 'Z');
    });
  });
}

/// "4", "G4", "S15" or "I 280 North", but not "Main Street" or "2nd Avenue".
bool IsRoadNumber(std::string_view s)
{
  size_t const digit = s.find_first_of("0123456789");
  if (digit == 0)
    return s.size() <= 4 && s.find_first_not_of("0123456789") == std::string_view::npos;
  return digit != std::string_view::npos && digit <= 4 && strings::IsASCIIString(s.substr(0, digit)) &&
         std::all_of(s.begin(), s.begin() + digit,
                     [](char c) { return c == ' ' || c == '-' || (c >= 'A' && c <= 'Z'); });
}

/// Splits signs like "G4, G15: 宝安, 福田", "S15" or "宝安, 福田".
void SetDestinations(std::string_view destinations, RouteSegment::RoadNameInfo & info)
{
  std::vector<std::string> refs;
  std::vector<std::string> names;
  if (auto const colon = destinations.find(": "); colon != std::string_view::npos)
  {
    refs = SplitSign(destinations.substr(0, colon));
    names = SplitSign(destinations.substr(colon + 2));
  }
  else
  {
    names = SplitSign(destinations);
    if (std::all_of(names.begin(), names.end(), &IsRoadNumber))
      refs.swap(names);
  }
  RemoveTranslated(names);
  info.m_destination_ref = strings::JoinStrings(refs, ";");
  info.m_destination = strings::JoinStrings(names, "; ");
}

lanes::LaneWay GetLaneWay(std::string_view way, bool leftHandTraffic)
{
  using enum lanes::LaneWay;
  if (way == "straight")
    return Through;
  if (way == "left")
    return Left;
  if (way == "right")
    return Right;
  if (way == "slight left")
    return SlightLeft;
  if (way == "slight right")
    return SlightRight;
  if (way == "sharp left")
    return SharpLeft;
  if (way == "sharp right")
    return SharpRight;
  if (way == "uturn")
    return leftHandTraffic ? ReverseRight : ReverseLeft;
  return None;
}

/// @return lanes of the road before the |intersection|.
lanes::LanesInfo GetLanes(json_t const * intersection, bool leftHandTraffic)
{
  lanes::LanesInfo res;
  bool hasRecommended = false;
  ForEach(json_object_get(intersection, "lanes"), [&](json_t const * lane)
  {
    auto & info = res.emplace_back();
    ForEach(json_object_get(lane, "indications"), [&](json_t const * way)
    {
      if (char const * name = json_string_value(way))
        if (auto const laneWay = GetLaneWay(name, leftHandTraffic); laneWay != lanes::LaneWay::None)
          info.laneWays.Add(laneWay);
    });

    json_t const * active = json_object_get(lane, "active");
    if (!json_is_true(active ? active : json_object_get(lane, "valid")))
      return;
    auto way = GetString(lane, "valid_indication");
    // OSRM doesn't tell the way, but it is known if there is only one.
    if (way.empty() && json_array_size(json_object_get(lane, "indications")) == 1)
      way = json_string_value(json_array_get(json_object_get(lane, "indications"), 0));
    info.recommendedWay = GetLaneWay(way, leftHandTraffic);
    hasRecommended |= info.recommendedWay != lanes::LaneWay::None;
  });
  if (!hasRecommended)
    res.clear();
  return res;
}

CarDirection GetCarDirection(std::string_view type, std::string_view modifier, bool leftHandTraffic)
{
  using enum CarDirection;

  if (type == "roundabout" || type == "rotary")
    return EnterRoundAbout;
  if (type == "exit roundabout" || type == "exit rotary")
    return LeaveRoundAbout;
  if (modifier == "uturn")
    return leftHandTraffic ? UTurnRight : UTurnLeft;
  // The road is the same or there is nothing to choose from.
  if (type == "new name" || type == "merge" || type == "notification" || type == "depart" || type == "use lane")
    return None;
  if (type == "off ramp")
  {
    if (modifier.find("left") != std::string_view::npos)
      return ExitHighwayToLeft;
    if (modifier.find("right") != std::string_view::npos)
      return ExitHighwayToRight;
  }

  if (modifier == "left")
    return TurnLeft;
  if (modifier == "right")
    return TurnRight;
  if (modifier == "slight left")
    return TurnSlightLeft;
  if (modifier == "slight right")
    return TurnSlightRight;
  if (modifier == "sharp left")
    return TurnSharpLeft;
  if (modifier == "sharp right")
    return TurnSharpRight;
  if (modifier == "straight" && type != "continue")
    return GoStraight;
  return None;
}

PedestrianDirection GetPedestrianDirection(CarDirection direction)
{
  if (IsLeftTurn(direction))
    return PedestrianDirection::TurnLeft;
  if (IsRightTurn(direction))
    return PedestrianDirection::TurnRight;
  if (direction == CarDirection::GoStraight)
    return PedestrianDirection::GoStraight;
  return PedestrianDirection::None;
}

uint8_t GetRoadTypes(json_t const * intersection)
{
  uint8_t res = 0;
  ForEach(json_object_get(intersection, "classes"), [&res](json_t const * value)
  {
    std::string_view const name = json_string_value(value) ? json_string_value(value) : "";
    if (name == "toll")
      res |= static_cast<uint8_t>(RoutingOptions::Option::Toll);
    else if (name == "motorway")
      res |= static_cast<uint8_t>(RoutingOptions::Option::Motorway);
    else if (name == "ferry")
      res |= static_cast<uint8_t>(RoutingOptions::Option::Ferry);
  });
  return res;
}

SpeedInUnits GetSpeedLimit(json_t const * maxspeed)
{
  double const speed = GetNumber(maxspeed, "speed");
  if (speed <= 0.0 || speed > 200.0)
    return {};
  auto const units =
      GetString(maxspeed, "unit") == "mph" ? measurement_utils::Units::Imperial : measurement_utils::Units::Metric;
  return {static_cast<MaxspeedType>(std::lround(speed)), units};
}

class RouteBuilder
{
public:
  explicit RouteBuilder(VehicleType vehicleType) : m_vehicleType(vehicleType) {}

  m2::PointD const & Back() const { return m_geometry.back(); }
  size_t GetSegmentsCount() const { return m_segments.size(); }

  void Start(m2::PointD const & point) { m_geometry.push_back(point); }

  /// Way between the point and the nearest road.
  void AddConnection(m2::PointD const & point)
  {
    double constexpr kMinLengthM = 1.0;
    double const speedMpS = m_vehicleType == VehicleType::Pedestrian ? 1.2 : 2.5;
    double const length = mercator::DistanceOnEarth(Back(), point);
    if (length >= kMinLengthM || m_segments.empty())
      AddSegment(point, length / speedMpS, {}, false /* onRoundabout */);
  }

  RouteSegment * AddSegment(m2::PointD const & point, double timeSec, RouteSegment::RoadNameInfo const & name,
                            bool onRoundabout)
  {
    m_time += timeSec;
    if (Back() == point && !m_segments.empty())
      return nullptr;

    m_meters += mercator::DistanceOnEarth(Back(), point);
    m_merc += Back().Length(point);

    // Alternative routes are compared by segments.
    auto const hash = std::hash<double>();
    size_t const id = hash(point.x) ^ (hash(point.y) << 1) ^ (hash(Back().x) << 2) ^ (hash(Back().y) << 3);
    Segment const segment(kFakeNumMwmId, static_cast<uint32_t>(id ^ (id >> 32)), 0 /* segmentIdx */,
                          true /* forward */);
    geometry::PointWithAltitude const junction(point, geometry::kInvalidAltitude);
    auto & res =
        m_segments.emplace_back(segment, TurnItem(static_cast<uint32_t>(m_segments.size() + 1), CarDirection::None),
                                junction, name, onRoundabout);
    res.SetDistancesAndTime(m_meters, m_merc, m_time);
    m_geometry.push_back(point);
    return &res;
  }

  /// Sets the turn at the end of the last segment.
  void SetTurn(CarDirection direction, uint32_t exit, lanes::LanesInfo && laneInfo)
  {
    if (m_segments.empty())
      return;

    auto const index = static_cast<uint32_t>(m_segments.size());
    TurnItem turn(index, direction, exit);
    if (m_vehicleType == VehicleType::Pedestrian)
      turn = TurnItem(index, direction == CarDirection::ReachedYourDestination
                                 ? PedestrianDirection::ReachedYourDestination
                                 : GetPedestrianDirection(direction));
    else if (m_vehicleType == VehicleType::Car && direction != CarDirection::None)
      turn.m_lanes = std::move(laneInfo);

    auto const & last = m_segments.back();
    RouteSegment segment(last.GetSegment(), turn, last.GetJunction(), last.GetRoadNameInfo(), last.IsOnRoundabout());
    segment.SetDistancesAndTime(last.GetDistFromBeginningMeters(), last.GetDistFromBeginningMerc(),
                                last.GetTimeFromBeginningSec());
    segment.SetSpeedLimit(last.GetSpeedLimit());
    segment.SetRoadTypes(last.GetRoadTypes());
    segment.SetRoadLanes(last.GetRoadLanes());
    m_segments.back() = std::move(segment);
  }

  Route Build(std::vector<Route::SubrouteAttrs> && subroutes, size_t passedIdx)
  {
    Route route;
    route.SetRouteSegments(std::move(m_segments));
    route.SetGeometry(m_geometry.begin(), m_geometry.end());
    route.SetSubroutes(std::move(subroutes), passedIdx);
    return route;
  }

private:
  VehicleType const m_vehicleType;
  std::vector<m2::PointD> m_geometry;
  std::vector<RouteSegment> m_segments;
  double m_time = 0.0;
  double m_meters = 0.0;
  double m_merc = 0.0;
};

void AddLeg(json_t const * leg, VehicleType vehicleType, RouteBuilder & builder)
{
  json_t const * steps = json_object_get(leg, "steps");
  json_t const * annotation = json_object_get(leg, "annotation");
  json_t const * durations = json_object_get(annotation, "duration");
  json_t const * maxspeeds = json_object_get(annotation, "maxspeed");

  std::vector<std::vector<m2::PointD>> geometries;
  size_t edges = 0;
  ForEach(steps, [&](json_t const * step)
  {
    geometries.push_back(online_router::DecodePolyline(std::string(GetString(step, "geometry"))));
    // The last step has the same point twice.
    if (json_t const * maneuver = json_object_get(step, "maneuver"); GetString(maneuver, "type") != "arrive")
      edges += geometries.back().empty() ? 0 : geometries.back().size() - 1;
  });
  bool const hasDurations = json_array_size(durations) == edges;
  bool const hasMaxspeeds = json_array_size(maxspeeds) == edges;

  // Types of roads by index of the edge.
  std::vector<uint8_t> roadTypes(edges, 0);
  std::vector<lanes::LanesInfo> arrows(edges);
  size_t prevIntersection = 0;
  ForEach(steps, [&](json_t const * step)
  {
    bool const leftHandTraffic = GetString(step, "driving_side") == "left";
    ForEach(json_object_get(step, "intersections"), [&](json_t const * intersection)
    {
      double const index = GetNumber(intersection, "geometry_index", -1.0);
      if (index >= 0.0 && index < edges)
        std::fill(roadTypes.begin() + static_cast<size_t>(index), roadTypes.end(), GetRoadTypes(intersection));
      if (index >= prevIntersection && index <= edges)
      {
        std::fill(arrows.begin() + prevIntersection, arrows.begin() + static_cast<size_t>(index),
                  GetLanes(intersection, leftHandTraffic));
        prevIntersection = static_cast<size_t>(index);
      }
    });
  });

  size_t edge = 0;
  for (size_t i = 0; i < geometries.size(); ++i)
  {
    json_t const * step = json_array_get(steps, i);
    json_t const * maneuver = json_object_get(step, "maneuver");
    auto const type = GetString(maneuver, "type");
    if (type == "arrive")
      break;

    bool const leftHandTraffic = GetString(step, "driving_side") == "left";
    auto const direction = GetCarDirection(type, GetString(maneuver, "modifier"), leftHandTraffic);
    if (i > 0)
      builder.SetTurn(direction, static_cast<uint32_t>(GetNumber(maneuver, "exit")),
                      GetLanes(json_array_get(json_object_get(step, "intersections"), 0), leftHandTraffic));

    RouteSegment::RoadNameInfo name(GetRoadName(GetString(step, "name")), std::string(GetString(step, "ref")),
                                    std::string(GetString(step, "exits")), "" /* destinationRef */,
                                    "" /* destination */,
                                    vehicleType == VehicleType::Car && (type == "off ramp" || type == "on ramp"));
    SetDestinations(GetString(step, "destinations"), name);
    if (edge < edges && (roadTypes[edge] & static_cast<uint8_t>(RoutingOptions::Option::Motorway)))
      name.m_highwayClass = ftypes::HighwayClass::Motorway;

    auto const & points = geometries[i];
    double length = 0.0;
    for (size_t j = 1; j < points.size(); ++j)
      length += mercator::DistanceOnEarth(points[j - 1], points[j]);
    double const stepTime = GetNumber(step, "duration");

    bool const onRoundabout = direction == CarDirection::EnterRoundAbout;
    for (size_t j = 1; j < points.size(); ++j, ++edge)
    {
      double const time = hasDurations ? json_number_value(json_array_get(durations, edge))
                        : length > 0   ? stepTime * mercator::DistanceOnEarth(points[j - 1], points[j]) / length
                                       : 0.0;
      if (auto * segment = builder.AddSegment(points[j], time, name, onRoundabout))
      {
        if (hasMaxspeeds)
          segment->SetSpeedLimit(GetSpeedLimit(json_array_get(maxspeeds, edge)));
        segment->SetRoadTypes(RoutingOptions(roadTypes[edge], VehicleType::Car));
        if (vehicleType == VehicleType::Car)
        {
          RouteSegment::RoadLanes roadLanes;
          roadLanes.m_isRoad = true;
          roadLanes.m_isLeftHandTraffic = GetString(step, "driving_side") == "left";
          roadLanes.m_forward = static_cast<uint8_t>(arrows[edge].size());
          roadLanes.m_isLink = name.m_isLink;
          roadLanes.m_highwayClass = name.m_highwayClass;
          roadLanes.m_arrows = std::move(arrows[edge]);
          segment->SetRoadLanes(roadLanes);
        }
      }
    }
  }
}

std::optional<Route> ParseRoute(json_t const * json, Checkpoints const & checkpoints, VehicleType vehicleType)
{
  json_t const * legs = json_object_get(json, "legs");
  size_t const passedIdx = checkpoints.GetPassedIdx();
  if (json_array_size(legs) + passedIdx != checkpoints.GetNumSubroutes())
    return {};

  auto const toPointWithAltitude = [](m2::PointD const & point)
  { return geometry::PointWithAltitude(point, geometry::kInvalidAltitude); };

  std::vector<Route::SubrouteAttrs> subroutes;
  for (size_t i = 0; i < passedIdx; ++i)
    subroutes.emplace_back(toPointWithAltitude(checkpoints.GetPoint(i)),
                           toPointWithAltitude(checkpoints.GetPoint(i + 1)), 0 /* beginSegmentIdx */,
                           0 /* endSegmentIdx */);

  RouteBuilder builder(vehicleType);
  builder.Start(checkpoints.GetPointFrom());
  for (size_t i = passedIdx; i < checkpoints.GetNumSubroutes(); ++i)
  {
    json_t const * leg = json_array_get(legs, i - passedIdx);
    size_t const begin = builder.GetSegmentsCount();
    auto const geometry = online_router::DecodePolyline(
        std::string(GetString(json_array_get(json_object_get(leg, "steps"), 0), "geometry")));
    if (geometry.empty())
      return {};

    auto const start = builder.Back();
    builder.AddConnection(geometry.front());
    AddLeg(leg, vehicleType, builder);
    builder.AddConnection(checkpoints.GetPoint(i + 1));
    subroutes.emplace_back(toPointWithAltitude(start), toPointWithAltitude(builder.Back()), begin,
                           builder.GetSegmentsCount());
  }
  builder.SetTurn(CarDirection::ReachedYourDestination, 0 /* exit */, {});
  return builder.Build(std::move(subroutes), passedIdx);
}

double GetLength(RouteBase const & route)
{
  return route.GetRouteSegments().back().GetDistFromBeginningMeters();
}

bool IsSame(RouteBase const & l, RouteBase const & r)
{
  double constexpr kMinDiffPart = 0.1;
  std::vector<uint32_t> ids;
  for (auto const & segment : l.GetRouteSegments())
    ids.push_back(segment.GetSegment().GetFeatureId());
  std::sort(ids.begin(), ids.end());

  double diff = 0.0;
  double prev = 0.0;
  for (auto const & segment : r.GetRouteSegments())
  {
    double const dist = segment.GetDistFromBeginningMeters();
    if (!std::binary_search(ids.begin(), ids.end(), segment.GetSegment().GetFeatureId()))
      diff += dist - prev;
    prev = dist;
  }
  return diff < kMinDiffPart * GetLength(r);
}

/// Climbs are shown for cyclists and pedestrians.
void AddAltitudes(std::string const & url, RouterDelegate const & delegate, std::vector<RouteBase> & routes)
{
  size_t constexpr kMaxPoints = 200;

  std::string body;
  std::vector<std::vector<double>> distances;
  for (auto const & route : routes)
  {
    auto & dists = distances.emplace_back();
    auto const add = [&](m2::PointD const & point, double dist)
    {
      auto const ll = mercator::ToLatLon(point);
      body += (body.empty() ? "" : ",") + ("{\"lat\":" + Coord(ll.m_lat)) + ",\"lon\":" + Coord(ll.m_lon) + "}";
      dists.push_back(dist);
    };
    add(route.GetSubroutes()[route.GetCurrentSubrouteIdx()].GetStart().GetPoint(), 0.0);
    double const step = GetLength(route) / kMaxPoints;
    for (auto const & segment : route.GetRouteSegments())
      if (segment.GetDistFromBeginningMeters() >= dists.back() + step)
        add(segment.GetJunction().GetPoint(), segment.GetDistFromBeginningMeters());
  }

  std::string response;
  if (Request(url + "/height", "{\"shape\":[" + body + "]}", kRebuildTimeoutSec, delegate, response) != 200)
    return;

  base::JSONPtr const root(json_loads(response.c_str(), 0, nullptr));
  json_t const * heights = json_object_get(root.get(), "height");
  size_t count = 0;
  for (auto const & dists : distances)
    count += dists.size();
  if (json_array_size(heights) != count)
    return;
  for (size_t i = 0; i < count; ++i)
    if (!json_is_number(json_array_get(heights, i)))
      return;

  size_t offset = 0;
  for (size_t i = 0; i < routes.size(); ++i)
  {
    auto const & dists = distances[i];
    auto const getAltitude = [&](double dist)
    {
      size_t const next = std::upper_bound(dists.begin(), dists.end(), dist) - dists.begin();
      size_t const r = std::min(next, dists.size() - 1);
      size_t const l = next > 0 ? next - 1 : 0;
      double const lh = json_number_value(json_array_get(heights, offset + l));
      double const rh = json_number_value(json_array_get(heights, offset + r));
      double const len = dists[r] - dists[l];
      return static_cast<geometry::Altitude>(std::lround(len > 0 ? lh + (rh - lh) * (dist - dists[l]) / len : lh));
    };
    routes[i].SetAltitudes(getAltitude);
    offset += dists.size();
  }
}

RouteKind GetKind(RoutePreference preference)
{
  switch (preference)
  {
  case RoutePreference::BigRoads: return RouteKind::BigRoads;
  case RoutePreference::SmallRoads: return RouteKind::SmallRoads;
  default: return RouteKind::Usual;
  }
}
}  // namespace

namespace online_router
{
std::vector<m2::PointD> DecodePolyline(std::string const & encoded)
{
  std::vector<m2::PointD> res;
  int64_t coords[2] = {0, 0};
  size_t i = 0;
  while (i < encoded.size())
  {
    for (auto & coord : coords)
    {
      uint64_t value = 0;
      int shift = 0;
      while (true)
      {
        if (i == encoded.size() || shift > 40)
          return {};
        int const c = static_cast<unsigned char>(encoded[i++]) - 63;
        if (c < 0 || c > 63)
          return {};
        value |= static_cast<uint64_t>(c & 0x1f) << shift;
        shift += 5;
        if (c < 0x20)
          break;
      }
      coord += (value & 1) ? ~static_cast<int64_t>(value >> 1) : static_cast<int64_t>(value >> 1);
    }
    ms::LatLon const ll(coords[0] / 1.0E6, coords[1] / 1.0E6);
    if (!ll.IsValid())
      return {};
    res.push_back(mercator::FromLatLon(ll));
  }
  return res;
}

std::string MakeValhallaRequest(Checkpoints const & checkpoints, m2::PointD const & startDirection,
                                VehicleType vehicleType, RoutePreference preference, uint32_t alternatives)
{
  std::string locations;
  for (size_t i = checkpoints.GetPassedIdx(); i <= checkpoints.GetNumSubroutes(); ++i)
  {
    auto const ll = mercator::ToLatLon(checkpoints.GetPoint(i));
    bool const isStart = locations.empty();
    locations += (isStart ? "" : ",") + ("{\"lat\":" + Coord(ll.m_lat)) + ",\"lon\":" + Coord(ll.m_lon);
    if (isStart && !startDirection.IsAlmostZero())
      locations += ",\"heading\":" + strings::to_string(std::lround(Bearing(startDirection)) % 360);
    locations += "}";
  }

  std::string costing;
  std::string options;
  switch (vehicleType)
  {
  case VehicleType::Pedestrian:
    costing = "pedestrian";
    if (preference == RoutePreference::BigRoads)
      options = R"("sidewalk_factor":0.6,"alley_factor":5,"walkway_factor":1.5,"driveway_factor":10)";
    else if (preference == RoutePreference::SmallRoads)
      options = R"("sidewalk_factor":2,"alley_factor":0.8,"walkway_factor":0.7)";
    else if (preference == RoutePreference::AvoidSteps)
      options = R"("step_penalty":600)";
    break;
  case VehicleType::Bicycle:
    costing = "bicycle";
    if (preference == RoutePreference::Shortest)
      options = R"("shortest":true)";
    else if (preference == RoutePreference::BigRoads)
      options = R"("use_roads":1)";
    else if (preference == RoutePreference::SmallRoads)
      options = R"("use_roads":0)";
    break;
  default:
    costing = "auto";
    if (preference == RoutePreference::PreferMotorways)
      options = R"("use_highways":1)";
    else if (preference == RoutePreference::AvoidMotorways)
      options = R"("use_highways":0)";
    else if (preference == RoutePreference::AvoidTolls)
      options = R"("use_tolls":0)";
    else if (preference == RoutePreference::BigRoads)
      options = R"("use_highways":1,"use_tracks":0,"use_living_streets":0,"maneuver_penalty":30)";
    else if (preference == RoutePreference::SmallRoads)
      options = R"("shortest":true)";
    break;
  }

  return "{\"locations\":[" + locations + "],\"costing\":\"" + costing + "\",\"costing_options\":{\"" + costing +
         "\":{" + options + "}},\"alternates\":" + strings::to_string(alternatives) +
         R"(,"format":"osrm","shape_format":"polyline6","filters":{"action":"include","attributes":[)"
         R"("shape_attributes.speed_limit","shape_attributes.time","shape_attributes.length"]}})";
}

std::string MakeOsrmUrl(std::string const & url, Checkpoints const & checkpoints, VehicleType vehicleType,
                        uint32_t alternatives)
{
  std::string res = url;
  if (res.ends_with(kOsrmPath))
  {
    res += vehicleType == VehicleType::Pedestrian ? "/walking"
         : vehicleType == VehicleType::Bicycle    ? "/cycling"
                                                  : "/driving";
  }
  for (size_t i = checkpoints.GetPassedIdx(); i <= checkpoints.GetNumSubroutes(); ++i)
  {
    auto const ll = mercator::ToLatLon(checkpoints.GetPoint(i));
    res += (i == checkpoints.GetPassedIdx() ? "/" : ";") + Coord(ll.m_lon) + "," + Coord(ll.m_lat);
  }
  return res + "?overview=false&geometries=polyline6&steps=true&annotations=duration&alternatives=" +
         (alternatives > 0 ? strings::to_string(alternatives) : "false");
}

std::string MakeLanesRequest(std::vector<m2::PointD> const & points)
{
  std::string polyline;
  int64_t prev[2] = {0, 0};
  for (auto const & point : points)
  {
    auto const ll = mercator::ToLatLon(point);
    int64_t const coords[2] = {std::llround(ll.m_lat * 1.0E6), std::llround(ll.m_lon * 1.0E6)};
    for (size_t i = 0; i < 2; ++i)
    {
      int64_t const diff = coords[i] - prev[i];
      auto value = static_cast<uint64_t>(diff) << 1;
      if (diff < 0)
        value = ~value;
      for (; value >= 0x20; value >>= 5)
        polyline += static_cast<char>((0x20 | (value & 0x1f)) + 63);
      polyline += static_cast<char>(value + 63);
      prev[i] = coords[i];
    }
  }

  std::string escaped;
  for (char const c : polyline)
  {
    if (c == '\\')
      escaped += '\\';
    escaped += c;
  }
  return "{\"encoded_polyline\":\"" + escaped +
         R"(","shape_match":"edge_walk","costing":"auto","filters":{"action":"include","attributes":[)"
         R"("edge.lane_count","edge.road_class","edge.use","edge.traversability",)"
         R"("edge.begin_shape_index","edge.end_shape_index"]}})";
}

std::vector<RouteSegment::RoadLanes> ParseLanes(std::string const & json, size_t pointsCount)
{
  base::JSONPtr const root(json_loads(json.c_str(), 0, nullptr));
  json_t const * edges = root ? json_object_get(root.get(), "edges") : nullptr;
  if (pointsCount < 2 || json_array_size(edges) == 0)
    return {};

  std::vector<RouteSegment::RoadLanes> res(pointsCount - 1);
  ForEach(edges, [&](json_t const * edge)
  {
    using enum ftypes::HighwayClass;
    double const begin = GetNumber(edge, "begin_shape_index", -1.0);
    double const end = GetNumber(edge, "end_shape_index", -1.0);
    if (begin < 0.0 || end <= begin || end > res.size())
      return;

    RouteSegment::RoadLanes lanes;
    lanes.m_isRoad = true;
    lanes.m_forward = static_cast<uint8_t>(std::clamp(GetNumber(edge, "lane_count"), 0.0, 16.0));
    lanes.m_isOneWay = GetString(edge, "traversability") != "both";
    auto const use = GetString(edge, "use");
    lanes.m_isLink = use == "ramp" || use == "turn_channel";
    auto const roadClass = GetString(edge, "road_class");
    lanes.m_highwayClass = roadClass == "motorway"  ? Motorway
                         : roadClass == "trunk"     ? Trunk
                         : roadClass == "primary"   ? Primary
                         : roadClass == "secondary" ? Secondary
                         : roadClass == "tertiary"  ? Tertiary
                                                    : LivingStreet;
    std::fill(res.begin() + static_cast<size_t>(begin), res.begin() + static_cast<size_t>(end), lanes);
  });
  return res;
}

std::vector<Route> ParseRoutes(std::string const & json, Checkpoints const & checkpoints, VehicleType vehicleType)
{
  std::vector<Route> res;
  base::JSONPtr const root(json_loads(json.c_str(), 0, nullptr));
  if (!root)
    return res;

  ForEach(json_object_get(root.get(), "routes"), [&](json_t const * route)
  {
    if (auto parsed = ParseRoute(route, checkpoints, vehicleType))
      res.push_back(std::move(*parsed));
  });
  return res;
}
}  // namespace online_router

// static
std::string const OnlineRouter::kDefaultUrl = "https://valhalla1.openstreetmap.de";

// static
bool OnlineRouter::IsSupported(VehicleType vehicleType)
{
  return vehicleType == VehicleType::Car || vehicleType == VehicleType::Bicycle ||
         vehicleType == VehicleType::Pedestrian;
}

// static
std::string OnlineRouter::GetUrl()
{
  std::string url;
  return settings::Get(kUrlKey, url) && !url.empty() ? url : kDefaultUrl;
}

// static
void OnlineRouter::SetUrl(std::string const & url)
{
  std::string_view trimmed = url;
  strings::Trim(trimmed);
  while (trimmed.ends_with('/'))
    trimmed.remove_suffix(1);
  settings::Set(kUrlKey, std::string(trimmed));
}

RouterResultCode OnlineRouter::CalculateRoute(Checkpoints const & checkpoints, m2::PointD const & startDirection,
                                              bool adjustToPrevRoute, RouterDelegate const & delegate,
                                              RoutesResult & result)
{
  std::string const url = GetUrl();
  bool const isOsrm = IsOsrm(url);
  double const timeout = adjustToPrevRoute ? kRebuildTimeoutSec : kTimeoutSec;

  auto const addRoutes = [&](RoutePreference preference, uint32_t alternatives)
  {
    std::string response;
    int const code = isOsrm ? Request(online_router::MakeOsrmUrl(url, checkpoints, m_vehicleType, alternatives),
                                      {} /* body */, timeout, delegate, response)
                            : Request(url + "/route",
                                      online_router::MakeValhallaRequest(checkpoints, startDirection, m_vehicleType,
                                                                         preference, alternatives),
                                      timeout, delegate, response);
    // Servers return 400 if there is no route.
    if (code != 200)
    {
      LOG(LWARNING, ("Online router error:", code));
      return code == 400 ? RouterResultCode::RouteNotFound : RouterResultCode::InternalError;
    }

    for (auto & route : online_router::ParseRoutes(response, checkpoints, m_vehicleType))
    {
      if (result.m_routes.size() >= kMaxRoutes)
        break;
      auto const isSame = [&route](RouteBase const & r) { return IsSame(r, route) || IsSame(route, r); };
      if (std::any_of(result.m_routes.begin(), result.m_routes.end(), isSame))
        continue;
      route.SetKind(GetKind(preference));
      result.m_routes.push_back(std::move(static_cast<RouteBase &>(route)));
    }
    return result.m_routes.empty() ? RouterResultCode::RouteNotFound : RouterResultCode::NoError;
  };

  result.m_routerName = GetName();
  result.m_routes.clear();
  result.m_activeIdx = 0;

  auto const preference = LoadRoutePreference(m_vehicleType);
  auto const code = addRoutes(preference, adjustToPrevRoute ? 0 : kAlternatives);
  if (delegate.IsCancelled())
    return RouterResultCode::Cancelled;
  if (code != RouterResultCode::NoError || adjustToPrevRoute || isOsrm)
    return code;

  // Alternatives which don't differ from the main route in the kind of roads are less useful.
  if (preference == RoutePreference::Recommended && result.m_routes.size() > 2)
    result.m_routes.resize(2);
  for (auto const other : {RoutePreference::BigRoads, RoutePreference::SmallRoads})
    if (other != preference && result.m_routes.size() < kMaxRoutes && !delegate.IsCancelled())
      addRoutes(other, 0 /* alternatives */);

  if (m_vehicleType != VehicleType::Car && !delegate.IsCancelled())
    AddAltitudes(url, delegate, result.m_routes);

  return delegate.IsCancelled() ? RouterResultCode::Cancelled : RouterResultCode::NoError;
}

// static
std::vector<RouteSegment::RoadLanes> OnlineRouter::LoadLanes(std::vector<m2::PointD> const & points)
{
  // The public server doesn't accept longer requests.
  size_t constexpr kMaxPoints = 16000;
  std::string const url = GetUrl();
  if (IsOsrm(url) || points.size() < 2 || points.size() > kMaxPoints)
    return {};

  RouterDelegate const delegate;
  std::string response;
  int const code =
      Request(url + "/trace_attributes", online_router::MakeLanesRequest(points), kTimeoutSec, delegate, response);
  if (code != 200)
  {
    LOG(LWARNING, ("Lanes of the route aren't loaded:", code));
    return {};
  }
  return online_router::ParseLanes(response, points.size());
}
}  // namespace routing
