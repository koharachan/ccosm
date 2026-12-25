#pragma once

#include "routing/route.hpp"
#include "routing/router.hpp"
#include "routing/routing_options.hpp"
#include "routing/vehicle_mask.hpp"

#include "geometry/point2d.hpp"

#include <string>
#include <vector>

namespace routing
{
/// Builds routes on a Valhalla or OSRM server, so downloaded maps are not needed.
///
/// Both servers answer in the OSRM format. Url with "/route/v1" is a full OSRM url and every other url is the root of
/// a Valhalla server. OSRM servers can't take the route preference into account.
class OnlineRouter : public IRouter
{
public:
  static std::string const kDefaultUrl;

  explicit OnlineRouter(VehicleType vehicleType) : m_vehicleType(vehicleType) {}

  static bool IsSupported(VehicleType vehicleType);
  static std::string GetUrl();
  /// @param url empty string returns the default server.
  static void SetUrl(std::string const & url);

  // IRouter overrides:
  std::string GetName() const override { return "online"; }
  void ClearState() override {}
  void SetGuides(GuidesTracks && /* guides */) override {}
  /// @return InternalError if the server isn't available and RouteNotFound if it doesn't know a route.
  RouterResultCode CalculateRoute(Checkpoints const & checkpoints, m2::PointD const & startDirection,
                                  bool adjustToPrevRoute, RouterDelegate const & delegate,
                                  RoutesResult & result) override;
  bool FindClosestProjectionToRoad(m2::PointD const &, m2::PointD const &, double, EdgeProj &) override
  {
    return false;
  }

  /// Asks the server about lanes of the route through |points|. It waits for the answer, so don't call it on the UI
  /// thread.
  /// @return lanes for each part between two points or an empty array if they aren't known.
  static std::vector<RouteSegment::RoadLanes> LoadLanes(std::vector<m2::PointD> const & points);

private:
  VehicleType const m_vehicleType;
};

namespace online_router
{
std::string MakeValhallaRequest(Checkpoints const & checkpoints, m2::PointD const & startDirection,
                                VehicleType vehicleType, RoutePreference preference, uint32_t alternatives);

std::string MakeOsrmUrl(std::string const & url, Checkpoints const & checkpoints, VehicleType vehicleType,
                        uint32_t alternatives);

/// @return an empty array if there are no correct routes in |json|.
std::vector<Route> ParseRoutes(std::string const & json, Checkpoints const & checkpoints, VehicleType vehicleType);

/// @param points not empty geometry of a route returned by Valhalla.
std::string MakeLanesRequest(std::vector<m2::PointD> const & points);
std::vector<RouteSegment::RoadLanes> ParseLanes(std::string const & json, size_t pointsCount);

/// Decodes a polyline with 6 digits after the decimal point to mercator points.
std::vector<m2::PointD> DecodePolyline(std::string const & encoded);
}  // namespace online_router
}  // namespace routing
