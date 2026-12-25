#pragma once

#include "base/exception.hpp"

#include <cstdint>
#include <string>
#include <string_view>
#include <unordered_map>
#include <vector>

/// Decoder of Mapbox Vector Tiles, https://github.com/mapbox/vector-tile-spec/tree/master/2.1
namespace mvt
{
DECLARE_EXCEPTION(DecodeException, RootException);

enum class GeomType : uint8_t
{
  Unknown = 0,
  Point = 1,
  Line = 2,
  Polygon = 3
};

struct Point
{
  int32_t x = 0;
  int32_t y = 0;
};

struct Feature
{
  std::string const & Get(std::string const & key) const;
  double GetNumber(std::string const & key, double defaultValue) const;
  bool IsTrue(std::string const & key) const;

  GeomType m_type = GeomType::Unknown;
  /// Points, lines or rings.
  std::vector<std::vector<Point>> m_geometry;
  /// Values are converted to strings.
  std::unordered_map<std::string, std::string> m_tags;
};

struct Layer
{
  std::string m_name;
  uint32_t m_extent = 4096;
  std::vector<Feature> m_features;
};

/// @throws DecodeException.
std::vector<Layer> Decode(std::string_view data);
}  // namespace mvt
