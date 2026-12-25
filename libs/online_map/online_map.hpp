#pragma once

#include "online_map/tile_features.hpp"

#include "base/thread_pool_delayed.hpp"

#include <chrono>
#include <functional>
#include <map>
#include <memory>
#include <mutex>
#include <string>
#include <vector>

namespace online_map
{
/// Downloads vector tiles and provides their features for the renderer. All the methods are thread-safe.
class OnlineMap
{
public:
  /// Is called from a worker thread when new tiles are ready.
  using UpdatedFn = std::function<void(m2::RectD const & rect)>;

  explicit OnlineMap(UpdatedFn && onUpdated);
  ~OnlineMap();

  /// @param url of a TileJSON file or a template with {z}, {x} and {y}. The empty url disables the online map.
  void SetSource(std::string const & url);
  bool IsEnabled() const;

  /// @return false if some tiles are not ready yet, so the offline map should be used. These tiles are being
  /// downloaded.
  bool ForEachFeatureID(m2::RectD const & rect, int scale, std::function<void(FeatureID const &)> const & fn);
  /// @return false if features belong to the offline map.
  bool ReadFeatures(std::vector<FeatureID> const & ids, std::function<void(FeatureType &)> const & fn) const;
  bool IsOnlineFeature(FeatureID const & id) const;

private:
  using Clock = std::chrono::steady_clock;

  struct Tile
  {
    std::shared_ptr<TileFeatures const> m_features;
    Clock::time_point m_lastUse;
    /// Downloading is repeated after errors.
    Clock::time_point m_retryTime;
    bool m_isLoading = false;
  };

  void Load(TileId const & id, std::string const & source);
  std::string GetTemplate(std::string const & source);
  void OnLoaded(TileId const & id, std::string const & source, std::shared_ptr<TileFeatures const> features);
  void RemoveOldTiles();

  UpdatedFn const m_onUpdated;

  mutable std::mutex m_mutex;
  std::string m_source;
  std::string m_template;
  std::map<TileId, Tile> m_tiles;
  m2::RectD m_updatedRect;
  bool m_isUpdateScheduled = false;

  /// Should be destroyed first.
  std::unique_ptr<base::DelayedThreadPool> m_threads;
};

/// @return tiles for a rect of the renderer on the scale.
std::vector<TileId> GetTiles(m2::RectD const & rect, int scale);
/// @return a template of tiles from a TileJSON file, relative addresses are supported.
std::string ParseTileJson(std::string const & json, std::string const & url);
std::string MakeTileUrl(std::string const & urlTemplate, TileId const & id);
}  // namespace online_map
