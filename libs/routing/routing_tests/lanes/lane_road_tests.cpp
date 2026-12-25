#include "testing/testing.hpp"

#include "routing/lanes/lane_road.hpp"
#include "routing/route.hpp"

namespace routing::turns::lanes::test
{
using ftypes::HighwayClass;

class RoadBuilder
{
public:
  RoadBuilder & Add(double lengthM, RouteSegment::RoadLanes const & lanes, CarDirection turn = CarDirection::None)
  {
    m_lengthM += lengthM;
    auto const index = static_cast<uint32_t>(m_segments.size() + 1);
    auto & segment = m_segments.emplace_back(Segment(0 /* mwmId */, index, 0 /* segmentIdx */, true /* forward */),
                                             TurnItem(index, turn), geometry::PointWithAltitude(),
                                             RouteSegment::RoadNameInfo(), false /* onRoundabout */);
    segment.SetDistancesAndTime(m_lengthM, 0.0, 0.0);
    segment.SetRoadLanes(lanes);
    return *this;
  }

  std::vector<LaneSection> Build(bool isLeftHandTraffic = false) const
  {
    return BuildLaneSections(m_segments, isLeftHandTraffic);
  }

private:
  std::vector<RouteSegment> m_segments;
  double m_lengthM = 0.0;
};

RouteSegment::RoadLanes MakeRoad(HighwayClass highwayClass, bool isOneWay, uint8_t forward = 0, LanesInfo arrows = {})
{
  RouteSegment::RoadLanes res;
  res.m_isRoad = true;
  res.m_highwayClass = highwayClass;
  res.m_isOneWay = isOneWay;
  res.m_forward = forward;
  res.m_arrows = std::move(arrows);
  return res;
}

UNIT_TEST(LaneRoad_ChangesLaneBeforeTurn)
{
  auto const primary = MakeRoad(HighwayClass::Primary, true /* isOneWay */, 3);
  for (bool const isLeft : {true, false})
  {
    auto const sections = RoadBuilder()
                              .Add(1000.0, primary)
                              .Add(1000.0, primary, isLeft ? CarDirection::TurnLeft : CarDirection::TurnRight)
                              .Add(500.0, primary)
                              .Build();
    TEST_EQUAL(sections.size(), 3, ());
    TEST_ALMOST_EQUAL_ABS(sections[0].m_endM, 1650.0, 1.0E-6, ());
    TEST_EQUAL(sections[0].m_predictedLane, 1, ());
    TEST_ALMOST_EQUAL_ABS(sections[1].m_endM, 2000.0, 1.0E-6, ());
    TEST_EQUAL(sections[1].m_predictedLane, isLeft ? 0 : 2, ());
    TEST_EQUAL(sections[2].m_predictedLane, isLeft ? 0 : 2, ());
    TEST(sections[0].m_isCountKnown, ());
  }
}

UNIT_TEST(LaneRoad_UsesArrows)
{
  LanesInfo const arrows = {{{LaneWay::Left}}, {{LaneWay::Left}}, {{LaneWay::Through}}, {{LaneWay::Right}}};
  auto const road = MakeRoad(HighwayClass::Secondary, true /* isOneWay */, 4, arrows);

  auto sections = RoadBuilder().Add(100.0, road, CarDirection::TurnLeft).Build();
  TEST_EQUAL(sections.size(), 1, ());
  TEST_EQUAL(sections[0].m_predictedLane, 0, ());
  TEST_EQUAL(sections[0].m_arrows.size(), 4, ());

  // There is no turn, so only the third lane is suitable.
  auto const next = MakeRoad(HighwayClass::Secondary, true /* isOneWay */, 2);
  sections = RoadBuilder().Add(100.0, road).Add(300.0, next).Build();
  TEST_EQUAL(sections.size(), 2, ());
  TEST_EQUAL(sections[0].m_predictedLane, 2, ());
}

UNIT_TEST(LaneRoad_GuessesLanes)
{
  auto sections = RoadBuilder()
                      .Add(100.0, MakeRoad(HighwayClass::Motorway, true /* isOneWay */))
                      .Add(100.0, MakeRoad(HighwayClass::Primary, false /* isOneWay */))
                      .Build();
  TEST_EQUAL(sections.size(), 2, ());
  TEST(!sections[0].m_isCountKnown && !sections[1].m_isCountKnown, ());
  TEST_EQUAL(sections[0].m_forward, 3, ());
  TEST_EQUAL(sections[0].m_backward, 0, ());
  TEST_EQUAL(sections[1].m_forward, 2, ());
  TEST_EQUAL(sections[1].m_backward, 2, ());
  TEST(sections[0].m_arrows.empty(), ());
}

UNIT_TEST(LaneRoad_Merge)
{
  LanesInfo const arrows = {{{LaneWay::Left}}, {{LaneWay::Through}}, {{LaneWay::Through}}};
  auto const count = MakeRoad(HighwayClass::Primary, false /* isOneWay */, 2);

  auto res = MergeRoadLanes(MakeRoad(HighwayClass::Undefined, true /* isOneWay */, 3, arrows), count);
  TEST_EQUAL(res.m_forward, 3, ());
  TEST_EQUAL(res.m_arrows.size(), 3, ());
  TEST(!res.m_isOneWay, ());

  res = MergeRoadLanes(MakeRoad(HighwayClass::Undefined, true /* isOneWay */), count);
  TEST_EQUAL(res.m_forward, 2, ());

  // The server returns one lane for motorways without data.
  res = MergeRoadLanes({}, MakeRoad(HighwayClass::Motorway, true /* isOneWay */, 1));
  TEST_EQUAL(res.m_forward, 0, ());
}

UNIT_TEST(LaneRoad_ForwardLanesOffset)
{
  TEST_ALMOST_EQUAL_ABS(GetForwardLanesOffset(3, 0, false), -1.5, 1.0E-9, ());
  TEST_ALMOST_EQUAL_ABS(GetForwardLanesOffset(2, 2, false), 0.0, 1.0E-9, ());
  TEST_ALMOST_EQUAL_ABS(GetForwardLanesOffset(2, 2, true), -2.0, 1.0E-9, ());
}
}  // namespace routing::turns::lanes::test
