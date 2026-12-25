#include "online_map/tile_features.hpp"

#include "indexer/classificator.hpp"
#include "indexer/feature_region_locator.hpp"
#include "indexer/mwm_set.hpp"
#include "indexer/scales.hpp"

#include "geometry/mercator.hpp"

#include "base/checked_cast.hpp"
#include "base/logging.hpp"

#include "3party/libtess2/Include/tesselator.h"

#include <algorithm>
#include <array>
#include <memory>

namespace online_map
{
namespace
{
class OnlineMwmInfo : public MwmInfo
{
public:
  explicit OnlineMwmInfo(TileId const & id)
  {
    // Names are in local languages, but big tiles have features of many regions.
    int constexpr kMinRegionZoom = 8;
    if (id.m_zoom >= kMinRegionZoom)
      m_data.SetLanguages(feature::RegionLocator::Instance().GetLocalLanguageIndexes(id.GetRect().Center()));

    // There are no metalines or borders for this type.
    m_minScale = 0;
    m_maxScale = scales::GetUpperWorldScale();
    SetStatus(STATUS_REGISTERED);
  }
};

std::string FindType(std::initializer_list<std::string> const & types)
{
  auto const & c = classif();
  for (auto const & type : types)
    if (c.GetTypeByReadableObjectName(type) != Classificator::INVALID_TYPE)
      return type;
  return {};
}

std::string GetRoadType(mvt::Feature const & f, std::string kind)
{
  auto const & subclass = f.Get("subclass");
  if (kind == "minor")
    kind = "residential";
  else if (kind == "minor_road")
    kind = "unclassified";
  else if (kind == "path" && !subclass.empty())
    kind = subclass == "platform" ? "footway" : subclass;
  else if (kind == "transit" && !subclass.empty())
    kind = subclass;
  else if (kind == "rail" && subclass != "rail" && !subclass.empty())
    kind = subclass;

  if (kind == "ferry")
    return FindType({"route-ferry"});

  // OpenMapTiles has "brunnel", Shortbread has "bridge" and "tunnel".
  bool const isTunnel = f.IsTrue("tunnel") || f.Get("brunnel") == "tunnel";
  bool const isBridge = f.IsTrue("bridge") || f.Get("brunnel") == "bridge";
  std::string const suffix = isTunnel ? "-tunnel" : isBridge ? "-bridge" : "";

  if (kind == "rail")
  {
    std::string const type = f.Get("service").empty() ? "railway-rail-main" : "railway-rail-service";
    return FindType({type + suffix, type});
  }

  bool const isLink = f.IsTrue("ramp") || f.IsTrue("link");
  if (isLink && !kind.ends_with("_link"))
    kind += "_link";
  return FindType({"highway-" + kind + suffix, "highway-" + kind, "railway-" + kind + suffix, "railway-" + kind,
                   "aeroway-" + kind});
}

std::string GetAreaType(std::string const & kind)
{
  static std::unordered_map<std::string, std::string> const kTypes = {{"wood", "landuse-forest"},
                                                                      {"forest", "landuse-forest"},
                                                                      {"rock", "natural-bare_rock"},
                                                                      {"ice", "natural-glacier"},
                                                                      {"swamp", "natural-wetland"},
                                                                      {"cemetery", "landuse-cemetery"},
                                                                      {"grave_yard", "landuse-cemetery"},
                                                                      {"grassland", "landuse-grass"},
                                                                      {"national_park", "boundary-national_park"},
                                                                      {"nature_reserve", "leisure-nature_reserve"}};
  if (auto const it = kTypes.find(kind); it != kTypes.end())
    return FindType({it->second});
  return FindType({"landuse-" + kind, "natural-" + kind, "leisure-" + kind, "amenity-" + kind, "tourism-" + kind,
                   "aeroway-" + kind});
}

std::string GetPoiType(mvt::Feature const & f)
{
  static std::array<char const *, 11> constexpr kKeys = {"amenity",  "shop",      "tourism", "leisure",
                                                         "historic", "railway",   "highway", "office",
                                                         "man_made", "emergency", "sport"};
  // Shortbread has the original tags.
  for (auto const * key : kKeys)
  {
    auto const & value = f.Get(key);
    if (value.empty())
      continue;
    auto res = FindType({std::string(key) + "-" + value});
    if (res.empty() && std::string_view(key) == "shop")
      res = "shop";
    if (!res.empty())
      return res;
  }

  auto const & subclass = f.Get("subclass");
  if (subclass.empty())
    return {};
  for (auto const * key : kKeys)
    if (auto res = FindType({std::string(key) + "-" + subclass}); !res.empty())
      return res;
  return f.Get("class") == "shop" ? "shop" : "";
}

std::string GetPlaceType(mvt::Feature const & f, std::string const & kind)
{
  int const level = static_cast<int>(f.GetNumber("admin_level", 0));
  if (kind == "capital" || (kind == "city" && f.GetNumber("capital", 0) == 2))
    return FindType({"place-city-capital-2", "place-city-capital", "place-city"});
  if (kind == "state_capital")
    return FindType({"place-city-capital-4", "place-city"});
  if (kind == "quarter")
    return FindType({"place-neighbourhood"});
  if (kind.empty() && level != 0)
    return FindType({level <= 2 ? "place-country" : "place-state"});
  return FindType({"place-" + kind});
}

/// @return a positive value for outer rings of polygons.
int64_t GetDoubleArea(std::vector<mvt::Point> const & ring)
{
  int64_t res = 0;
  for (size_t i = 0; i < ring.size(); ++i)
  {
    auto const & p1 = ring[i];
    auto const & p2 = ring[(i + 1) % ring.size()];
    res += static_cast<int64_t>(p1.x) * p2.y - static_cast<int64_t>(p2.x) * p1.y;
  }
  return res;
}

/// @return triangles, an empty vector for a degenerate polygon.
std::vector<m2::PointD> Triangulate(std::vector<std::vector<m2::PointD>> const & rings)
{
  int constexpr kVerticesInPolygon = 3;
  std::unique_ptr<TESStesselator, decltype(&tessDeleteTess)> tess(tessNewTess(nullptr), &tessDeleteTess);
  for (auto const & ring : rings)
    tessAddContour(tess.get(), 2 /* size */, ring.data(), sizeof(m2::PointD), base::checked_cast<int>(ring.size()));

  std::vector<m2::PointD> res;
  if (!tessTesselate(tess.get(), TESS_WINDING_ODD, TESS_POLYGONS, kVerticesInPolygon, 2 /* vertexSize */, nullptr))
    return res;

  auto const * vertices = tessGetVertices(tess.get());
  auto const * elements = tessGetElements(tess.get());
  int const count = tessGetElementCount(tess.get()) * kVerticesInPolygon;
  res.reserve(count);
  for (int i = 0; i < count; i += kVerticesInPolygon)
  {
    if (std::find(elements + i, elements + i + kVerticesInPolygon, TESS_UNDEF) != elements + i + kVerticesInPolygon)
      continue;
    for (int j = i; j < i + kVerticesInPolygon; ++j)
      res.emplace_back(vertices[elements[j] * 2], vertices[elements[j] * 2 + 1]);
  }
  return res;
}

void SetNames(mvt::Feature const & f, StringUtf8Multilang & names)
{
  size_t constexpr kPrefixSize = 5;
  for (auto const & [key, value] : f.m_tags)
  {
    if (value.empty() || !key.starts_with("name"))
      continue;
    if (key.size() == kPrefixSize - 1)
      names.AddString(localisation::kDefaultNameIndex, value);
    // It's "name:zh" in OpenMapTiles and "name_zh" in Shortbread, unknown languages are ignored.
    else if (key[kPrefixSize - 1] == ':' || key[kPrefixSize - 1] == '_')
    {
      auto const index = StringUtf8Multilang::GetCodeByOSMTag("name:" + key.substr(kPrefixSize));
      if (index != localisation::kUnsupportedLanguageIndex)
        names.AddString(index, value);
    }
  }
}
}  // namespace

class TileFeatures::Object : public osm::MapObject
{
public:
  Object(FeatureID const & id, uint32_t type, feature::GeomType geomType, mvt::Feature const & feature)
  {
    m_featureID = id;
    m_types.Assign(type);
    m_geomType = geomType;
    SetNames(feature, m_name);
  }

  void SetHouseNumber(std::string const & number) { m_houseNumber = number; }
  void SetMetadata(MetadataID id, std::string const & value) { m_metadata.Set(id, value); }

  void SetPoint(m2::PointD const & point)
  {
    m_mercator = point;
    m_rect.Add(point);
  }

  void SetLine(std::vector<m2::PointD> && points)
  {
    m_points = std::move(points);
    AddToRect(m_points);
  }

  void SetTriangles(std::vector<m2::PointD> && points)
  {
    m_triangles = std::move(points);
    AddToRect(m_triangles);
  }

  m2::RectD const & GetRect() const { return m_rect; }

private:
  void AddToRect(std::vector<m2::PointD> const & points)
  {
    for (auto const & p : points)
      m_rect.Add(p);
    m_mercator = m_rect.Center();
  }

  m2::RectD m_rect;
};

m2::RectD TileId::GetRect() const
{
  double const size = mercator::Bounds::kRangeX / (1 << m_zoom);
  double const x = mercator::Bounds::kMinX + m_x * size;
  double const y = mercator::Bounds::kMaxY - m_y * size;
  return {x, y - size, x + size, y};
}

std::string DebugPrint(TileId const & id)
{
  return std::to_string(id.m_zoom) + "/" + std::to_string(id.m_x) + "/" + std::to_string(id.m_y);
}

std::string GetFeatureType(std::string_view layer, mvt::Feature const & f)
{
  auto const & kind = f.Get("class").empty() ? f.Get("kind") : f.Get("class");

  if (layer == "ocean" || (layer == "water" && kind == "ocean"))
    return FindType({"natural-coastline"});
  if (layer == "water" || layer == "water_polygons")
    return FindType({"natural-water-" + kind, "natural-water"});
  if (layer == "waterway" || layer == "water_lines")
  {
    // OpenMapTiles has the same names in this layer.
    std::string const suffix = f.IsTrue("tunnel") || f.Get("brunnel") == "tunnel" ? "-tunnel" : "";
    return FindType({"waterway-" + kind + suffix, "waterway-" + kind});
  }
  if (layer == "water_name" || layer == "water_polygons_labels")
    return FindType({"natural-water-" + kind, "natural-" + kind, "natural-water"});

  if (layer == "landcover" || layer == "landuse" || layer == "land" || layer == "sites" || layer == "park")
  {
    auto const & subclass = f.Get("subclass");
    auto res = subclass.empty() ? std::string() : GetAreaType(subclass);
    return res.empty() ? GetAreaType(kind) : res;
  }

  if (layer == "transportation" || layer == "transportation_name" || layer == "streets" || layer == "street_labels" ||
      layer == "aeroway" || layer == "ferries")
    return GetRoadType(f, kind);
  if (layer == "street_polygons")
    return FindType({"highway-" + kind + "-area", "highway-pedestrian-area"});

  if (layer == "building" || layer == "buildings")
    return FindType({"building"});
  if (layer == "housenumber" || layer == "addresses")
    return FindType({"building-address"});

  if (layer == "poi" || layer == "pois")
    return GetPoiType(f);
  if (layer == "public_transport")
    return FindType({"highway-" + kind, "railway-" + kind, "amenity-" + kind, "aeroway-" + kind});
  if (layer == "aerodrome_label")
    return FindType({"aeroway-aerodrome"});
  if (layer == "mountain_peak" || layer == "mountain_peaks")
    return FindType({"natural-" + kind});

  if (layer == "place" || layer == "place_labels" || layer == "boundary_labels")
    return GetPlaceType(f, kind);
  if ((layer == "boundary" || layer == "boundaries") && !f.IsTrue("maritime"))
  {
    int const level = static_cast<int>(f.GetNumber("admin_level", 0));
    if (level >= 2 && level <= 4)
      return FindType({"boundary-administrative-" + std::to_string(level)});
  }
  return {};
}

TileFeatures::TileFeatures(TileId const & id, std::vector<mvt::Layer> const & layers)
  : m_mwmId(std::make_shared<OnlineMwmInfo>(id))
{
  for (auto const & layer : layers)
    for (auto const & feature : layer.m_features)
      AddFeature(id, layer, feature);
}

TileFeatures::~TileFeatures() = default;

size_t TileFeatures::GetCount() const
{
  return m_objects.size();
}

bool TileFeatures::IsOnlineMwm(MwmSet::MwmId const & id)
{
  return dynamic_cast<OnlineMwmInfo const *>(id.GetInfo().get()) != nullptr;
}

void TileFeatures::AddFeature(TileId const & id, mvt::Layer const & layer, mvt::Feature const & feature)
{
  auto const typeName = GetFeatureType(layer.m_name, feature);
  if (typeName.empty())
    return;
  uint32_t const type = classif().GetTypeByReadableObjectName(typeName);

  auto const rect = id.GetRect();
  double const scale = rect.SizeX() / layer.m_extent;
  auto const convert = [&](std::vector<mvt::Point> const & points)
  {
    std::vector<m2::PointD> res;
    res.reserve(points.size());
    for (auto const & p : points)
      res.emplace_back(rect.minX() + p.x * scale, rect.maxY() - p.y * scale);
    return res;
  };
  auto const add = [&](feature::GeomType geomType) -> Object &
  {
    return m_objects.emplace_back(FeatureID(m_mwmId, base::checked_cast<uint32_t>(m_objects.size())), type, geomType,
                                  feature);
  };

  switch (feature.m_type)
  {
  case mvt::GeomType::Point:
  {
    if (feature.m_geometry.empty())
      break;
    auto const extent = static_cast<int32_t>(layer.m_extent);
    for (auto const & p : feature.m_geometry.front())
    {
      // Points near the border are repeated in the neighbour tiles.
      if (p.x < 0 || p.y < 0 || p.x >= extent || p.y >= extent)
        continue;
      auto & object = add(feature::GeomType::Point);
      object.SetPoint(convert({p}).front());
      auto const & number = feature.Get("housenumber");
      if (!number.empty())
        object.SetHouseNumber(number);
    }
    break;
  }
  case mvt::GeomType::Line:
    for (auto const & line : feature.m_geometry)
      if (line.size() >= 2)
        add(feature::GeomType::Line).SetLine(convert(line));
    break;
  case mvt::GeomType::Polygon:
  {
    bool const isBuilding = typeName.starts_with("building");
    // Buildings of a block are often merged into one feature, but there is a limit for the size of a 3D object.
    size_t constexpr kMaxBuildingPoints = 1500;

    std::vector<std::vector<m2::PointD>> rings;
    auto const addPolygon = [&]
    {
      auto const triangles = Triangulate(rings);
      size_t const step = isBuilding ? kMaxBuildingPoints : triangles.size();
      for (size_t i = 0; i < triangles.size(); i += step)
      {
        auto & object = add(feature::GeomType::Area);
        object.SetTriangles({triangles.begin() + i, triangles.begin() + std::min(i + step, triangles.size())});
        if (auto const & height = feature.Get("render_height"); !height.empty())
          object.SetMetadata(feature::Metadata::FMD_HEIGHT, height);
        if (auto const & height = feature.Get("render_min_height"); !height.empty())
          object.SetMetadata(feature::Metadata::FMD_MIN_HEIGHT, height);
      }
      rings.clear();
    };

    for (auto const & ring : feature.m_geometry)
    {
      if (ring.size() < 3)
        continue;
      // Outer rings are clockwise on the screen, holes follow them.
      if (GetDoubleArea(ring) > 0 && !rings.empty())
        addPolygon();
      rings.push_back(convert(ring));
    }
    if (!rings.empty())
      addPolygon();
    break;
  }
  case mvt::GeomType::Unknown: break;
  }
}

void TileFeatures::ForEachID(m2::RectD const & rect, std::function<void(FeatureID const &)> const & fn) const
{
  for (auto const & object : m_objects)
    if (rect.IsIntersect(object.GetRect()))
      fn(object.GetID());
}

std::unique_ptr<FeatureType> TileFeatures::GetFeature(uint32_t index) const
{
  CHECK_LESS(index, m_objects.size(), ());
  return FeatureType::CreateFromMapObject(m_objects[index]);
}
}  // namespace online_map
