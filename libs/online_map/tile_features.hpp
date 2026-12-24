#pragma once

#include "online_map/mvt.hpp"

#include "indexer/feature.hpp"
#include "indexer/feature_decl.hpp"
#include "indexer/map_object.hpp"
#include "indexer/mwm_set.hpp"

#include "geometry/rect2d.hpp"

#include <functional>
#include <memory>
#include <string>
#include <string_view>
#include <vector>

namespace online_map
{
/// Address of a tile in the common Web Mercator scheme.
struct TileId
{
  auto operator<=>(TileId const &) const = default;

  m2::RectD GetRect() const;

  int m_zoom = 0;
  int m_x = 0;
  int m_y = 0;
};

std::string DebugPrint(TileId const & id);

/// Features of a vector tile which are converted to the types of the offline map, so they are drawn by the same styles.
/// Supported schemas: OpenMapTiles (OpenFreeMap, Planetiler) and Shortbread (VersaTiles).
class TileFeatures
{
public:
  class Object;

  TileFeatures(TileId const & id, std::vector<mvt::Layer> const & layers);
  ~TileFeatures();

  void ForEachID(m2::RectD const & rect, std::function<void(FeatureID const &)> const & fn) const;
  std::unique_ptr<FeatureType> GetFeature(uint32_t index) const;

  MwmSet::MwmId const & GetMwmId() const { return m_mwmId; }
  static bool IsOnlineMwm(MwmSet::MwmId const & id);
  size_t GetCount() const;

private:
  void AddFeature(TileId const & id, mvt::Layer const & layer, mvt::Feature const & feature);

  /// There is no file, it's a unique owner of IDs.
  MwmSet::MwmId m_mwmId;
  std::vector<Object> m_objects;
};

/// @return a readable type of the classificator, e.g. "highway-primary", or an empty string for unsupported features.
std::string GetFeatureType(std::string_view layer, mvt::Feature const & feature);
}  // namespace online_map
