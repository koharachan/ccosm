#include "online_map/online_map.hpp"

#include "platform/http_client.hpp"
#include "platform/platform.hpp"

#include "coding/file_reader.hpp"
#include "coding/file_writer.hpp"
#include "coding/zlib.hpp"

#include "geometry/mercator.hpp"

#include "base/file_name_utils.hpp"
#include "base/logging.hpp"
#include "base/math.hpp"
#include "base/string_utils.hpp"

#include "cppjansson/cppjansson.hpp"

#include <algorithm>
#include <cmath>
#include <iterator>

namespace online_map
{
namespace
{
int constexpr kMaxTileZoom = 14;
size_t constexpr kThreadsCount = 4;
size_t constexpr kMaxTilesInMemory = 128;
size_t constexpr kMaxFilesInCache = 5000;
double constexpr kTimeoutSec = 20.0;
auto constexpr kCachePeriod = 7 * 24 * 3600;
auto constexpr kRetryPeriod = std::chrono::seconds(30);
/// Every update redraws the map, so tiles are grouped.
auto constexpr kUpdateDelay = std::chrono::milliseconds(300);
/// Features are read soon after their IDs, so used tiles should not be removed.
auto constexpr kMinTileLifetime = std::chrono::seconds(30);

std::string GetCacheDir()
{
  return base::JoinPath(GetPlatform().TmpDir(), "online_map");
}

std::string GetCachePath(std::string const & urlTemplate, TileId const & id)
{
  auto const source = strings::to_string(std::hash<std::string>()(urlTemplate));
  return base::JoinPath(GetCacheDir(), source + "_" + strings::to_string(id.m_zoom) + "_" + strings::to_string(id.m_x) +
                                           "_" + strings::to_string(id.m_y) + ".mvt");
}

bool Download(std::string const & url, std::string & data)
{
  platform::HttpClient request(url);
  request.SetTimeout(kTimeoutSec);
  // There are no data for the tile, e.g. in an ocean.
  return request.RunHttpRequest(
      data, [](platform::HttpClient const & r) { return r.ErrorCode() == 200 || r.ErrorCode() == 204; });
}

/// Compressed files can be returned by static servers.
void Decompress(std::string & data)
{
  if (!data.starts_with("\x1f\x8b"))
    return;
  std::string res;
  coding::ZLib::Inflate const inflate(coding::ZLib::Inflate::Format::GZip);
  if (!inflate(data, std::back_inserter(res)))
    MYTHROW(mvt::DecodeException, ("Wrong gzip data"));
  data = std::move(res);
}

bool ReadCache(std::string const & path, std::string & data)
{
  if (!Platform::IsFileExistsByFullPath(path) || time(nullptr) - Platform::GetFileModificationTime(path) > kCachePeriod)
    return false;
  try
  {
    FileReader(path).ReadAsString(data);
    return true;
  }
  catch (RootException const & e)
  {
    LOG(LWARNING, ("Can't read a cached tile", e.Msg()));
    return false;
  }
}

void WriteCache(std::string const & path, std::string const & data)
{
  if (!Platform::MkDirChecked(GetCacheDir()))
    return;
  try
  {
    FileWriter(path).Write(data.data(), data.size());
  }
  catch (RootException const & e)
  {
    LOG(LWARNING, ("Can't write a cached tile", e.Msg()));
  }
}

void TrimCache()
{
  Platform::FilesList files;
  Platform::GetFilesByExt(GetCacheDir(), ".mvt", files);
  if (files.size() <= kMaxFilesInCache)
    return;
  std::vector<std::pair<time_t, std::string>> sorted;
  for (auto const & file : files)
  {
    auto const path = base::JoinPath(GetCacheDir(), file);
    sorted.emplace_back(Platform::GetFileModificationTime(path), path);
  }
  std::sort(sorted.begin(), sorted.end());
  for (size_t i = 0; i < sorted.size() - kMaxFilesInCache / 2; ++i)
    Platform::RemoveFileIfExists(sorted[i].second);
}
}  // namespace

std::vector<TileId> GetTiles(m2::RectD const & rect, int scale)
{
  int const zoom = math::Clamp(scale - 1, 0, kMaxTileZoom);
  int const count = 1 << zoom;
  double const size = mercator::Bounds::kRangeX / count;
  // Neighbour tiles are not needed if the borders are the same.
  double const eps = size * 1e-6;
  auto const toIndex = [&](double offset)
  { return math::Clamp(static_cast<int>(std::floor(offset / size)), 0, count - 1); };
  int const minX = toIndex(rect.minX() - mercator::Bounds::kMinX + eps);
  int const maxX = toIndex(rect.maxX() - mercator::Bounds::kMinX - eps);
  int const minY = toIndex(mercator::Bounds::kMaxY - rect.maxY() + eps);
  int const maxY = toIndex(mercator::Bounds::kMaxY - rect.minY() - eps);

  std::vector<TileId> res;
  for (int x = minX; x <= maxX; ++x)
    for (int y = minY; y <= maxY; ++y)
      res.push_back({zoom, x, y});
  return res;
}

std::string ParseTileJson(std::string const & json, std::string const & url)
{
  try
  {
    base::Json const root(json);
    auto const * tiles = json_object_get(root.get(), "tiles");
    if (!json_is_array(tiles) || json_array_size(tiles) == 0)
      return {};
    auto const * value = json_array_get(tiles, 0);
    if (!json_is_string(value))
      return {};
    std::string const res = json_string_value(value);
    if (res.starts_with("http"))
      return res;
    auto const hostEnd = url.find('/', url.find("://") + 3);
    if (res.starts_with("/"))
      return url.substr(0, hostEnd) + res;
    return url.substr(0, url.rfind('/') + 1) + res;
  }
  catch (RootException const & e)
  {
    LOG(LWARNING, ("Wrong TileJSON", e.Msg()));
    return {};
  }
}

std::string MakeTileUrl(std::string const & urlTemplate, TileId const & id)
{
  std::string res = urlTemplate;
  strings::ReplaceFirst(res, "{z}", strings::to_string(id.m_zoom));
  strings::ReplaceFirst(res, "{x}", strings::to_string(id.m_x));
  strings::ReplaceFirst(res, "{y}", strings::to_string(id.m_y));
  return res;
}

OnlineMap::OnlineMap(UpdatedFn && onUpdated)
  : m_onUpdated(std::move(onUpdated))
  , m_threads(std::make_unique<base::DelayedThreadPool>(kThreadsCount))
{}

OnlineMap::~OnlineMap()
{
  m_threads->ShutdownAndJoin();
}

void OnlineMap::SetSource(std::string const & url)
{
  std::lock_guard lock(m_mutex);
  if (m_source == url)
    return;
  m_source = url;
  m_template = url.find("{z}") == std::string::npos ? "" : url;
  m_tiles.clear();
  if (!url.empty())
    m_threads->Push([] { TrimCache(); });
}

bool OnlineMap::IsEnabled() const
{
  std::lock_guard lock(m_mutex);
  return !m_source.empty();
}

bool OnlineMap::ForEachFeatureID(m2::RectD const & rect, int scale, std::function<void(FeatureID const &)> const & fn)
{
  std::vector<std::shared_ptr<TileFeatures const>> ready;
  {
    std::lock_guard lock(m_mutex);
    if (m_source.empty())
      return false;

    bool isReady = true;
    auto const now = Clock::now();
    for (auto const & id : GetTiles(rect, scale))
    {
      auto & tile = m_tiles[id];
      tile.m_lastUse = now;
      if (tile.m_features)
      {
        ready.push_back(tile.m_features);
        continue;
      }
      isReady = false;
      if (tile.m_isLoading || now < tile.m_retryTime)
        continue;
      tile.m_isLoading = true;
      m_threads->Push([this, id, source = m_source] { Load(id, source); });
    }
    if (!isReady)
      return false;
  }
  for (auto const & features : ready)
    features->ForEachID(rect, fn);
  return true;
}

bool OnlineMap::ReadFeatures(std::vector<FeatureID> const & ids, std::function<void(FeatureType &)> const & fn) const
{
  if (ids.empty() || !IsOnlineFeature(ids.front()))
    return false;

  std::shared_ptr<TileFeatures const> features;
  for (auto const & id : ids)
  {
    if (!features || features->GetMwmId() != id.m_mwmId)
    {
      features.reset();
      std::lock_guard lock(m_mutex);
      for (auto const & [_, tile] : m_tiles)
        if (tile.m_features && tile.m_features->GetMwmId() == id.m_mwmId)
          features = tile.m_features;
    }
    // The source could be changed.
    if (features)
      fn(*features->GetFeature(id.m_index));
  }
  return true;
}

bool OnlineMap::IsOnlineFeature(FeatureID const & id) const
{
  return TileFeatures::IsOnlineMwm(id.m_mwmId);
}

std::string OnlineMap::GetTemplate(std::string const & source)
{
  {
    std::lock_guard lock(m_mutex);
    if (m_source != source || !m_template.empty())
      return m_template;
  }
  std::string json;
  if (!Download(source, json))
    return {};
  auto const res = ParseTileJson(json, source);
  std::lock_guard lock(m_mutex);
  if (m_source == source)
    m_template = res;
  return res;
}

void OnlineMap::Load(TileId const & id, std::string const & source)
{
  std::shared_ptr<TileFeatures const> features;
  try
  {
    auto const urlTemplate = GetTemplate(source);
    if (!urlTemplate.empty())
    {
      auto const path = GetCachePath(urlTemplate, id);
      std::string data;
      bool const isCached = ReadCache(path, data);
      if (isCached || Download(MakeTileUrl(urlTemplate, id), data))
      {
        Decompress(data);
        features = std::make_shared<TileFeatures>(id, mvt::Decode(data));
        if (!isCached)
          WriteCache(path, data);
      }
    }
  }
  catch (RootException const & e)
  {
    LOG(LWARNING, ("Can't load the tile", id, e.Msg()));
  }
  OnLoaded(id, source, std::move(features));
}

void OnlineMap::OnLoaded(TileId const & id, std::string const & source, std::shared_ptr<TileFeatures const> features)
{
  std::lock_guard lock(m_mutex);
  if (m_source != source)
    return;

  auto & tile = m_tiles[id];
  tile.m_isLoading = false;
  tile.m_lastUse = Clock::now();
  if (!features)
  {
    tile.m_retryTime = Clock::now() + kRetryPeriod;
    return;
  }
  tile.m_features = std::move(features);
  RemoveOldTiles();

  m_updatedRect.Add(id.GetRect());
  if (m_isUpdateScheduled)
    return;
  m_isUpdateScheduled = true;
  m_threads->PushDelayed(kUpdateDelay, [this]
  {
    m2::RectD rect;
    {
      std::lock_guard lock(m_mutex);
      std::swap(rect, m_updatedRect);
      m_isUpdateScheduled = false;
    }
    m_onUpdated(rect);
  });
}

void OnlineMap::RemoveOldTiles()
{
  if (m_tiles.size() <= kMaxTilesInMemory)
    return;
  auto const minTime = Clock::now() - kMinTileLifetime;
  std::vector<std::pair<Clock::time_point, TileId>> old;
  for (auto const & [id, tile] : m_tiles)
    if (!tile.m_isLoading && tile.m_lastUse < minTime)
      old.emplace_back(tile.m_lastUse, id);
  std::sort(old.begin(), old.end());
  size_t const count = std::min(old.size(), m_tiles.size() - kMaxTilesInMemory);
  for (size_t i = 0; i < count; ++i)
    m_tiles.erase(old[i].second);
}
}  // namespace online_map
