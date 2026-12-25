#include "testing/testing.hpp"

#include "drape_frontend/lane_geometry.hpp"

#include "geometry/mercator.hpp"

namespace lane_geometry_tests
{
using namespace df;

double constexpr kMeter = 1.0 / 111194.9;

/// Goes to the north and then to the east.
void InitTurn(LaneRoad & road, uint8_t forward, uint8_t backward, uint8_t firstLane, uint8_t secondLane)
{
  road.m_points = {mercator::FromLatLon(0.0, 0.0), mercator::FromLatLon(200.0 * kMeter, 0.0),
                   mercator::FromLatLon(200.0 * kMeter, 200.0 * kMeter)};
  road.m_sections = {{200.0, forward, backward, firstLane, {}}, {400.0, forward, backward, secondLane, {}}};
}

UNIT_TEST(LaneGeometry_Offsets)
{
  LaneRoad road;
  InitTurn(road, 2, 1, 1, 0);
  {
    LaneGeometry const geometry(road);
    auto const offsets = geometry.GetOffsets(100.0);
    TEST_ALMOST_EQUAL_ABS(offsets.m_left, -3.5, 1.0E-6, ());
    TEST_ALMOST_EQUAL_ABS(offsets.m_forwardLeft, 0.0, 1.0E-6, ());
    TEST_ALMOST_EQUAL_ABS(offsets.m_right, 7.0, 1.0E-6, ());
    TEST_ALMOST_EQUAL_ABS(offsets.m_predicted, 5.25, 1.0E-6, ());
  }
  road.m_isLeftHandTraffic = true;
  LaneGeometry const geometry(road);
  auto const offsets = geometry.GetOffsets(100.0);
  TEST_ALMOST_EQUAL_ABS(offsets.m_left, -7.0, 1.0E-6, ());
  TEST_ALMOST_EQUAL_ABS(offsets.m_right, 3.5, 1.0E-6, ());
  TEST_ALMOST_EQUAL_ABS(offsets.m_predicted, -1.75, 1.0E-6, ());
}

UNIT_TEST(LaneGeometry_TurnIsSmooth)
{
  LaneRoad road;
  InitTurn(road, 3, 0, 2, 0);
  LaneGeometry const geometry(road);
  TEST_EQUAL(geometry.GetBends().size(), 1, ());
  TEST(geometry.GetBends()[0].m_isJunction, ());

  // The car is on the right lane before the turn and on the left one after it.
  auto const before = geometry.GetPredictedPose(100.0);
  TEST_ALMOST_EQUAL_ABS(before.m_position.x, 3.5 * kMeter, 1.0E-7, ());
  auto const after = geometry.GetPredictedPose(300.0);
  TEST_ALMOST_EQUAL_ABS(after.m_position.y, mercator::LatToY(200.0 * kMeter) + 3.5 * kMeter, 1.0E-7, ());

  for (double d = 1.0; d < geometry.GetLengthM(); d += 1.0)
  {
    auto const prev = geometry.GetPredictedPose(d - 1.0);
    auto const cur = geometry.GetPredictedPose(d);
    TEST_LESS(mercator::DistanceOnEarth(prev.m_position, cur.m_position), 2.5, (d));
    TEST_GREATER(m2::DotProduct(prev.m_direction, cur.m_direction), 0.9, (d));
  }
}

UNIT_TEST(LaneGeometry_ChangesLaneSmoothly)
{
  LaneRoad road;
  road.m_points = {mercator::FromLatLon(0.0, 0.0), mercator::FromLatLon(400.0 * kMeter, 0.0)};
  road.m_sections = {{200.0, 2, 0, 0, {}}, {400.0, 2, 0, 1, {}}};
  LaneGeometry const geometry(road);
  TEST_ALMOST_EQUAL_ABS(geometry.GetOffsets(170.0).m_predicted, -1.75, 1.0E-6, ());
  TEST_ALMOST_EQUAL_ABS(geometry.GetOffsets(200.0).m_predicted, 0.0, 0.05, ());
  TEST_ALMOST_EQUAL_ABS(geometry.GetOffsets(230.0).m_predicted, 1.75, 1.0E-6, ());
}

UNIT_TEST(LaneGeometry_Project)
{
  LaneRoad road;
  InitTurn(road, 1, 0, 0, 0);
  LaneGeometry const geometry(road);
  auto const point = mercator::FromLatLon(50.0 * kMeter, 5.0 * kMeter);
  TEST_ALMOST_EQUAL_ABS(geometry.Project(point, -1.0, 30.0), 50.0, 0.1, ());
  TEST_ALMOST_EQUAL_ABS(geometry.Project(point, 380.0, 30.0), 50.0, 0.1, ());
  TEST_LESS(geometry.Project(mercator::FromLatLon(50.0 * kMeter, 100.0 * kMeter), 40.0, 30.0), 0.0, ());
}
}  // namespace lane_geometry_tests
