#include "online_map/mvt.hpp"

#include "base/string_utils.hpp"

#include <cstring>

namespace mvt
{
namespace
{
class ProtobufReader
{
public:
  explicit ProtobufReader(std::string_view data) : m_data(data) {}

  /// @return false at the end of the message.
  bool Next()
  {
    if (m_data.empty())
      return false;
    uint64_t const key = ReadVarint();
    m_field = static_cast<uint32_t>(key >> 3);
    m_wireType = static_cast<uint32_t>(key & 7);
    return true;
  }

  uint32_t Field() const { return m_field; }

  uint64_t ReadVarint()
  {
    uint64_t res = 0;
    for (uint32_t shift = 0; shift < 64; shift += 7)
    {
      if (m_data.empty())
        break;
      auto const byte = static_cast<uint8_t>(m_data.front());
      m_data.remove_prefix(1);
      res |= static_cast<uint64_t>(byte & 0x7F) << shift;
      if ((byte & 0x80) == 0)
        return res;
    }
    MYTHROW(DecodeException, ("Wrong varint"));
  }

  std::string_view ReadBytes()
  {
    if (m_wireType != 2)
      MYTHROW(DecodeException, ("Unexpected wire type", m_wireType));
    return Take(ReadVarint());
  }

  template <typename T>
  T ReadFixed()
  {
    T res;
    std::memcpy(&res, Take(sizeof(T)).data(), sizeof(T));
    return res;
  }

  void Skip()
  {
    switch (m_wireType)
    {
    case 0: ReadVarint(); break;
    case 1: Take(8); break;
    case 2: ReadBytes(); break;
    case 5: Take(4); break;
    default: MYTHROW(DecodeException, ("Unknown wire type", m_wireType));
    }
  }

  bool IsEmpty() const { return m_data.empty(); }

private:
  std::string_view Take(uint64_t size)
  {
    if (size > m_data.size())
      MYTHROW(DecodeException, ("Unexpected end of data"));
    auto const res = m_data.substr(0, size);
    m_data.remove_prefix(size);
    return res;
  }

  std::string_view m_data;
  uint32_t m_field = 0;
  uint32_t m_wireType = 0;
};

int64_t DecodeZigZag(uint64_t value)
{
  return static_cast<int64_t>(value >> 1) ^ -static_cast<int64_t>(value & 1);
}

std::string DecodeValue(std::string_view data)
{
  std::string res;
  ProtobufReader reader(data);
  while (reader.Next())
  {
    switch (reader.Field())
    {
    case 1: res = reader.ReadBytes(); break;
    case 2: res = strings::to_string(reader.ReadFixed<float>()); break;
    case 3: res = strings::to_string(reader.ReadFixed<double>()); break;
    case 4:
    case 5: res = strings::to_string(static_cast<int64_t>(reader.ReadVarint())); break;
    case 6: res = strings::to_string(DecodeZigZag(reader.ReadVarint())); break;
    case 7: res = reader.ReadVarint() ? "true" : "false"; break;
    default: reader.Skip();
    }
  }
  return res;
}

std::vector<std::vector<Point>> DecodeGeometry(std::string_view data, GeomType type)
{
  uint32_t constexpr kMoveTo = 1;
  uint32_t constexpr kLineTo = 2;
  uint32_t constexpr kClosePath = 7;

  std::vector<std::vector<Point>> res;
  ProtobufReader reader(data);
  Point cursor;
  while (!reader.IsEmpty())
  {
    uint64_t const command = reader.ReadVarint();
    uint32_t const id = command & 7;
    if (id == kClosePath)
      continue;
    if (id != kMoveTo && id != kLineTo)
      MYTHROW(DecodeException, ("Unknown command", id));

    // Every point takes data, so a wrong count finishes with an exception.
    for (uint64_t i = 0; i < (command >> 3); ++i)
    {
      cursor.x = static_cast<int32_t>(cursor.x + DecodeZigZag(reader.ReadVarint()));
      cursor.y = static_cast<int32_t>(cursor.y + DecodeZigZag(reader.ReadVarint()));
      if (res.empty() || (id == kMoveTo && type != GeomType::Point))
        res.emplace_back();
      res.back().push_back(cursor);
    }
  }
  return res;
}

Layer DecodeLayer(std::string_view data)
{
  Layer layer;
  std::vector<std::string> keys;
  std::vector<std::string> values;
  std::vector<std::string_view> features;
  ProtobufReader reader(data);
  while (reader.Next())
  {
    switch (reader.Field())
    {
    case 1: layer.m_name = reader.ReadBytes(); break;
    case 2: features.push_back(reader.ReadBytes()); break;
    case 3: keys.emplace_back(reader.ReadBytes()); break;
    case 4: values.push_back(DecodeValue(reader.ReadBytes())); break;
    case 5: layer.m_extent = static_cast<uint32_t>(reader.ReadVarint()); break;
    default: reader.Skip();
    }
  }
  if (layer.m_extent == 0)
    MYTHROW(DecodeException, ("Wrong extent"));

  layer.m_features.reserve(features.size());
  for (auto const & featureData : features)
  {
    Feature feature;
    std::string_view tags;
    std::string_view geometry;
    ProtobufReader featureReader(featureData);
    while (featureReader.Next())
    {
      switch (featureReader.Field())
      {
      case 2: tags = featureReader.ReadBytes(); break;
      case 3:
      {
        auto const type = featureReader.ReadVarint();
        feature.m_type = type <= 3 ? static_cast<GeomType>(type) : GeomType::Unknown;
        break;
      }
      case 4: geometry = featureReader.ReadBytes(); break;
      default: featureReader.Skip();
      }
    }

    ProtobufReader tagsReader(tags);
    while (!tagsReader.IsEmpty())
    {
      auto const key = tagsReader.ReadVarint();
      auto const value = tagsReader.ReadVarint();
      if (key >= keys.size() || value >= values.size())
        MYTHROW(DecodeException, ("Wrong index of a tag"));
      feature.m_tags.emplace(keys[key], values[value]);
    }
    feature.m_geometry = DecodeGeometry(geometry, feature.m_type);
    layer.m_features.push_back(std::move(feature));
  }
  return layer;
}
}  // namespace

std::string const & Feature::Get(std::string const & key) const
{
  static std::string const kEmpty;
  auto const it = m_tags.find(key);
  return it == m_tags.end() ? kEmpty : it->second;
}

double Feature::GetNumber(std::string const & key, double defaultValue) const
{
  double res;
  return strings::to_double(Get(key), res) ? res : defaultValue;
}

bool Feature::IsTrue(std::string const & key) const
{
  auto const & value = Get(key);
  return value == "true" || value == "1";
}

std::vector<Layer> Decode(std::string_view data)
{
  std::vector<Layer> res;
  ProtobufReader reader(data);
  while (reader.Next())
  {
    if (reader.Field() == 3)
      res.push_back(DecodeLayer(reader.ReadBytes()));
    else
      reader.Skip();
  }
  return res;
}
}  // namespace mvt
