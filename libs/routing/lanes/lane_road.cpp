#include "routing/lanes/lane_road.hpp"

#include "routing/lanes/lanes_recommendation.hpp"

#include <algorithm>
#include <cmath>
#include <optional>

namespace routing::turns::lanes
{
namespace
{
using ftypes::HighwayClass;

uint8_t constexpr kMaxLanes = 8;

uint8_t GuessLanesCount(RouteSegment::RoadLanes const & road)
{
  if (road.m_isLink)
    return 1;
  switch (road.m_highwayClass)
  {
  case HighwayClass::Motorway:
  case HighwayClass::Trunk: return 3;
  case HighwayClass::Primary:
  case HighwayClass::Secondary: return 2;
  default: return 1;
  }
}

/// How far before the maneuver the car changes to its lane.
double GetPrepareDistanceM(HighwayClass highwayClass)
{
  switch (highwayClass)
  {
  case HighwayClass::Motorway: return 1000.0;
  case HighwayClass::Trunk: return 600.0;
  case HighwayClass::Primary:
  case HighwayClass::Secondary: return 350.0;
  default: return 200.0;
  }
}

bool IsLeft(CarDirection turn)
{
  return IsTurnMadeFromLeft(turn);
}

bool IsRight(CarDirection turn)
{
  return IsTurnMadeFromRight(turn);
}

std::vector<uint8_t> GetLanesForTurn(LanesInfo lanes, CarDirection turn)
{
  for (auto & lane : lanes)
    lane.recommendedWay = LaneWay::None;
  std::vector<uint8_t> res;
  if (!impl::SetRecommendedLaneWays(turn, lanes) && !impl::SetRecommendedLaneWaysApproximately(turn, lanes) &&
      !impl::SetUnrestrictedLaneAsRecommended(turn, lanes))
  {
    return res;
  }
  for (size_t i = 0; i < lanes.size(); ++i)
    if (lanes[i].recommendedWay != LaneWay::None)
      res.push_back(static_cast<uint8_t>(i));
  return res;
}
}  // namespace

double GetForwardLanesOffset(uint8_t forward, uint8_t backward, bool isLeftHandTraffic)
{
  if (backward == 0)
    return -forward / 2.0;
  return isLeftHandTraffic ? -forward : 0.0;
}

RouteSegment::RoadLanes MergeRoadLanes(RouteSegment::RoadLanes const & withArrows,
                                       RouteSegment::RoadLanes const & withCount)
{
  auto res = withArrows;
  res.m_isOneWay = withCount.m_isOneWay;
  res.m_isLink = withCount.m_isLink;
  res.m_highwayClass = withCount.m_highwayClass;
  if (res.m_arrows.empty())
  {
    res.m_forward = withCount.m_forward;
    // It is also the default value for roads without data.
    if (withCount.m_forward == 1 && GuessLanesCount(withCount) > 2)
      res.m_forward = 0;
  }
  return res;
}

std::vector<LaneSection> BuildLaneSections(std::vector<RouteSegment> const & segments, bool isLeftHandTraffic)
{
  std::vector<LaneSection> sections;
  // Classes of roads before the end of each section.
  std::vector<HighwayClass> classes;

  RouteSegment::RoadLanes const * prev = nullptr;
  for (auto const & segment : segments)
  {
    auto const & road = segment.GetRoadLanes();
    bool const isNew = sections.empty() || sections.back().m_turn != CarDirection::None || !(*prev == road);
    if (isNew && (road.m_isRoad || sections.empty()))
    {
      LaneSection section;
      section.m_isCountKnown = road.m_forward != 0;
      section.m_forward = std::min(road.m_forward != 0 ? road.m_forward : GuessLanesCount(road), kMaxLanes);
      if (!road.m_isOneWay)
        section.m_backward = std::min(
            road.m_backward != 0 ? road.m_backward : std::min(section.m_forward, GuessLanesCount(road)), kMaxLanes);
      if (road.m_arrows.size() == section.m_forward)
        section.m_arrows = road.m_arrows;
      sections.push_back(std::move(section));
      classes.push_back(road.m_highwayClass);
      prev = &road;
    }

    auto & section = sections.back();
    section.m_endM = segment.GetDistFromBeginningMeters();
    auto const & turn = segment.GetTurn();
    section.m_turn = turn.m_turn;
    if (!turn.IsTurnNone() && turn.m_lanes.size() == section.m_forward)
      section.m_arrows = turn.m_lanes;
  }

  // The car changes its lane inside of long sections.
  std::vector<CarDirection> targets(sections.size(), CarDirection::None);
  {
    CarDirection turn = CarDirection::None;
    double turnM = 0.0;
    for (size_t i = sections.size(); i-- > 0;)
    {
      if (IsLeft(sections[i].m_turn) || IsRight(sections[i].m_turn))
      {
        turn = sections[i].m_turn;
        turnM = sections[i].m_endM;
      }
      else if (sections[i].m_turn != CarDirection::None)
      {
        turn = CarDirection::None;
      }
      if (turn == CarDirection::None)
        continue;

      double const beginM = i == 0 ? 0.0 : sections[i - 1].m_endM;
      double const prepareM = turnM - GetPrepareDistanceM(classes[i]);
      if (prepareM >= sections[i].m_endM)
        continue;
      targets[i] = turn;
      if (prepareM <= beginM)
        continue;

      LaneSection before = sections[i];
      before.m_endM = prepareM;
      before.m_turn = CarDirection::None;
      before.m_arrows.clear();
      sections.insert(sections.begin() + i, std::move(before));
      targets.insert(targets.begin() + i, CarDirection::None);
      classes.insert(classes.begin() + i, classes[i]);
    }
  }

  std::optional<double> prevOffset;
  for (size_t i = 0; i < sections.size(); ++i)
  {
    auto & section = sections[i];
    std::vector<uint8_t> candidates;
    if (!section.m_arrows.empty())
    {
      if (targets[i] != CarDirection::None)
        candidates = GetLanesForTurn(section.m_arrows, targets[i]);
      if (candidates.empty())
        candidates = GetLanesForTurn(section.m_arrows, CarDirection::GoStraight);
    }
    if (candidates.empty())
      for (uint8_t lane = 0; lane < section.m_forward; ++lane)
        candidates.push_back(lane);

    if (IsLeft(targets[i]))
    {
      section.m_predictedLane = candidates.front();
    }
    else if (IsRight(targets[i]))
    {
      section.m_predictedLane = candidates.back();
    }
    else
    {
      double const first = GetForwardLanesOffset(section.m_forward, section.m_backward, isLeftHandTraffic) + 0.5;
      double wanted;
      CarDirection const lastTurn = i == 0 ? CarDirection::None : sections[i - 1].m_turn;
      if (IsLeft(lastTurn))
        wanted = first;
      else if (IsRight(lastTurn))
        wanted = first + section.m_forward - 1;
      else if (prevOffset)
        wanted = *prevOffset;
      else
        wanted = first + (section.m_forward - 1) / 2.0;
      // The outer lane is more likely than the overtaking one.
      wanted += isLeftHandTraffic ? -0.01 : 0.01;
      section.m_predictedLane = *std::min_element(candidates.begin(), candidates.end(), [&](uint8_t l, uint8_t r)
      { return std::abs(first + l - wanted) < std::abs(first + r - wanted); });
    }
    prevOffset =
        GetForwardLanesOffset(section.m_forward, section.m_backward, isLeftHandTraffic) + 0.5 + section.m_predictedLane;
  }
  return sections;
}
}  // namespace routing::turns::lanes
