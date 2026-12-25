#include "testing/testing.hpp"

#include "online_map/mvt.hpp"
#include "online_map/online_map.hpp"
#include "online_map/tile_features.hpp"

#include "indexer/classificator_loader.hpp"

#include "geometry/mercator.hpp"

#include "base/stl_helpers.hpp"

#include <cmath>
#include <string>

namespace online_map_tests
{
using namespace online_map;

std::string Field(int number, std::string const & data)
{
  return std::string(1, static_cast<char>(number << 3 | 2)) + static_cast<char>(data.size()) + data;
}

std::string MakeTile()
{
  // MoveTo(0, 0), LineTo(+10, +10).
  std::string const geometry = {9, 0, 0, 10, 20, 20};
  std::string const feature = Field(2, {0, 0, 1, 1}) + std::string({3 << 3, 2}) + Field(4, geometry);
  return Field(3, Field(1, "transportation_name") + Field(2, feature) + Field(3, "class") + Field(3, "name:zh") +
                      Field(4, Field(1, "primary")) + Field(4, Field(1, "弥敦道")));
}

UNIT_TEST(OnlineMap_Decode)
{
  auto const layers = mvt::Decode(MakeTile());
  TEST_EQUAL(layers.size(), 1, ());
  TEST_EQUAL(layers[0].m_features.size(), 1, ());
  auto const & feature = layers[0].m_features[0];
  TEST_EQUAL(feature.Get("class"), "primary", ());
  TEST_EQUAL(feature.m_geometry.size(), 1, ());
  TEST_EQUAL(feature.m_geometry[0].size(), 2, ());
  TEST_EQUAL(feature.m_geometry[0][1].x, 10, ());

  auto const tile = MakeTile();
  for (size_t size = 1; size < tile.size(); ++size)
    TEST_THROW(mvt::Decode(tile.substr(0, size)), exception, (size));
}

UNIT_TEST(OnlineMap_Features)
{
  classificator::Load();
  TileId const id{14, 13380, 7150};
  TileFeatures const features(id, mvt::Decode(MakeTile()));
  TEST_EQUAL(features.GetCount(), 1, ());

  size_t count = 0;
  features.ForEachID(id.GetRect(), [&](FeatureID const & featureId)
  {
    ++count;
    TEST(TileFeatures::IsOnlineMwm(featureId.m_mwmId), ());
    auto const feature = features.GetFeature(featureId.m_index);
    TEST_EQUAL(feature->GetGeomType(), feature::GeomType::Line, ());
    TEST_EQUAL(feature->GetName(localisation::kChineseLanguageIndex), "弥敦道", ());
    auto const languages = feature->GetLanguages();
    TEST(base::IsExist(languages, localisation::kChineseLanguageIndex), (languages));
  });
  TEST_EQUAL(count, 1, ());
  TEST(!TileFeatures::IsOnlineMwm({}), ());
}

UNIT_TEST(OnlineMap_Polygons)
{
  classificator::Load();
  mvt::Feature feature;
  feature.m_type = mvt::GeomType::Polygon;
  // A building with a hole and one more building.
  feature.m_geometry = {{{0, 0}, {30, 0}, {30, 30}, {0, 30}},
                        {{10, 10}, {10, 20}, {20, 20}, {20, 10}},
                        {{40, 0}, {50, 0}, {50, 10}, {40, 10}}};
  mvt::Layer layer;
  layer.m_name = "building";
  layer.m_features.push_back(feature);

  TileId const id{14, 13380, 7150};
  TileFeatures const features(id, {layer});
  TEST_EQUAL(features.GetCount(), 2, ());

  double const unit = id.GetRect().SizeX() / layer.m_extent;
  double area = 0;
  features.GetFeature(0)->ForEachTriangle([&](m2::PointD const & p1, m2::PointD const & p2, m2::PointD const & p3)
  { area += std::abs(m2::CrossProduct(p2 - p1, p3 - p1)) / 2 / (unit * unit); }, FeatureType::BEST_GEOMETRY);
  TEST_ALMOST_EQUAL_ABS(area, 800.0, 1.0, ());
}

UNIT_TEST(OnlineMap_Types)
{
  classificator::Load();
  auto const type = [](std::string_view layer, std::unordered_map<std::string, std::string> const & tags)
  {
    mvt::Feature feature;
    feature.m_tags = tags;
    return GetFeatureType(layer, feature);
  };
  TEST_EQUAL(type("transportation", {{"class", "motorway"}, {"brunnel", "bridge"}}), "highway-motorway-bridge", ());
  TEST_EQUAL(type("streets", {{"kind", "motorway"}, {"link", "true"}}), "highway-motorway_link", ());
  TEST_EQUAL(type("transportation", {{"class", "path"}, {"subclass", "steps"}}), "highway-steps", ());
  TEST_EQUAL(type("transportation", {{"class", "minor"}}), "highway-residential", ());
  TEST_EQUAL(type("ocean", {}), "natural-coastline", ());
  TEST_EQUAL(type("poi", {{"class", "bus"}, {"subclass", "bus_stop"}}), "highway-bus_stop", ());
  TEST_EQUAL(type("pois", {{"amenity", "restaurant"}}), "amenity-restaurant", ());
  TEST_EQUAL(type("boundaries", {{"admin_level", "2"}, {"maritime", "true"}}), "", ());
  TEST_EQUAL(type("unknown", {{"class", "x"}}), "", ());
}

UNIT_TEST(OnlineMap_Urls)
{
  std::string const url = "https://example.com/maps/tiles.json";
  TEST_EQUAL(ParseTileJson(R"({"tiles":["https://a.b/{z}/{x}/{y}.pbf"]})", url), "https://a.b/{z}/{x}/{y}.pbf", ());
  TEST_EQUAL(ParseTileJson(R"({"tiles":["/t/{z}/{x}/{y}"]})", url), "https://example.com/t/{z}/{x}/{y}", ());
  TEST_EQUAL(ParseTileJson(R"({"tiles":["{z}/{x}/{y}"]})", url), "https://example.com/maps/{z}/{x}/{y}", ());
  TEST_EQUAL(ParseTileJson("{}", url), "", ());
  TEST_EQUAL(ParseTileJson("<html>", url), "", ());
  TEST_EQUAL(MakeTileUrl("https://a.b/{z}/{x}/{y}.pbf", {3, 4, 5}), "https://a.b/3/4/5.pbf", ());
}

UNIT_TEST(OnlineMap_Tiles)
{
  TileId const id{14, 13380, 7150};
  auto const tiles = GetTiles(id.GetRect(), 15);
  TEST_EQUAL(tiles.size(), 1, (tiles));
  TEST_EQUAL(tiles[0], id, ());
  TEST_EQUAL(GetTiles(id.GetRect(), 18).size(), 1, ());
  TEST_EQUAL(GetTiles(mercator::Bounds::FullRect(), 1).size(), 1, ());
}
}  // namespace online_map_tests
