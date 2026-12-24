#include "testing/testing.hpp"

#include "routing/routing_integration_tests/routing_test_tools.hpp"

#include "routing/route.hpp"
#include "routing/routing_callbacks.hpp"
#include "routing/routing_options.hpp"

#include "geometry/mercator.hpp"

#include "base/scope_guard.hpp"

namespace alternatives_test
{
using namespace routing;

double GetLengthM(RouteBase const & route)
{
  return route.GetRouteSegments().back().GetDistFromBeginningMeters();
}

RoutesResult Calculate(VehicleType type, ms::LatLon const & from, ms::LatLon const & to, RoutePreference preference)
{
  auto const saved = LoadRoutePreference(type);
  SCOPE_GUARD(restore, [&] { SaveRoutePreference(type, saved); });
  SaveRoutePreference(type, preference);

  RouterDelegate delegate;
  RoutesResult result;
  auto & router = integration::GetVehicleComponents(type).GetRouter();
  auto const code = router.CalculateRoute(Checkpoints(mercator::FromLatLon(from), mercator::FromLatLon(to)),
                                          m2::PointD::Zero(), false /* adjust */, delegate, result);
  TEST_EQUAL(code, RouterResultCode::NoError, ());
  for (auto const & r : result.m_routes)
    LOG(LINFO, (type, "kind:", static_cast<int>(r.GetKind()), "meters:", GetLengthM(r),
                "seconds:", r.GetTotalTimeSec()));
  return result;
}

ms::LatLon constexpr kMongKok{22.3193, 114.1694};
ms::LatLon constexpr kYuenLong{22.4450, 114.0222};
ms::LatLon constexpr kShamShuiPo{22.3307, 114.1622};
ms::LatLon constexpr kTsimShaTsui{22.2976, 114.1722};

UNIT_TEST(HongKong_CarAlternatives)
{
  TEST_GREATER(Calculate(VehicleType::Car, kMongKok, kYuenLong, RoutePreference::Recommended).m_routes.size(), 1, ());
}

UNIT_TEST(HongKong_BigRoadsVsSmallRoads)
{
  for (auto const type : {VehicleType::Car, VehicleType::Bicycle, VehicleType::Pedestrian})
  {
    auto const big = Calculate(type, kShamShuiPo, kTsimShaTsui, RoutePreference::BigRoads);
    auto const small = Calculate(type, kShamShuiPo, kTsimShaTsui, RoutePreference::SmallRoads);
    TEST(big.m_routes[0].GetKind() == RouteKind::BigRoads, (type));
    TEST(small.m_routes[0].GetKind() == RouteKind::SmallRoads, (type));
    // Main streets are often the shortest way for pedestrians, but they are slower than footways.
    if (type == VehicleType::Pedestrian)
      TEST_LESS(small.m_routes[0].GetTotalTimeSec(), big.m_routes[0].GetTotalTimeSec(), ());
    else
      TEST_LESS(GetLengthM(small.m_routes[0]), GetLengthM(big.m_routes[0]), (type));
    // Small roads should not lead to roads which are too slow for the vehicle.
    TEST_LESS(small.m_routes[0].GetTotalTimeSec(), big.m_routes[0].GetTotalTimeSec() * 1.5, (type));
  }
}
}  // namespace alternatives_test
