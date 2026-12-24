#pragma once

#include "routing/lanes/lane_info.hpp"

#include "i18n/get_text_by_id.hpp"
#include "platform/measurement_utils.hpp"

#include "base/string_utils.hpp"

#include <memory>
#include <string>

namespace routing
{
namespace turns
{
namespace sound
{
struct Notification;

/// GetTtsText is responsible for generating text message for TTS in a specified locale
/// by notification. To get this message use operator().
/// If the message is not available for specified locale GetTtsText tries to find it in
/// English locale.
class GetTtsText
{
public:
  std::string GetTurnNotification(Notification const & notification) const;

  std::string GetRecalculatingNotification() const;
  /// @return a whole phrase from sound-strings, for example "you_have_reached_the_destination".
  std::string GetPhrase(std::string const & textId) const { return GetTextById(textId); }

  std::string GetOffRouteNotification(uint32_t distanceUnits, measurement_utils::Units lengthUnits) const;

  /// \param speedLimitUnits is a speed limit of the camera in user's units or 0 if it's unknown.
  std::string GetSpeedCameraNotification(uint32_t speedLimitUnits) const;

  /// @return an empty string if the locale has no text for it, as well as the methods below.
  std::string GetSpeedLimitNotification(uint32_t speedLimitUnits) const;

  std::string GetSpeedingNotification() const;

  /// For example: "Use the left 2 lanes".
  std::string GetLanesNotification(lanes::LanesInfo const & lanes) const;

  /// \brief Sets a locale.
  /// @param locale is a string representation of locale. For example "en", "ru", "zh-Hant" and so on.
  /// \note See sound/tts/languages.txt for the full list of available locales.
  void SetLocale(std::string const & locale);

  /// @return current TTS locale. For example "en", "ru", "zh-Hant" and so on.
  /// \note The method returns correct locale after SetLocale has been called.
  /// If not, it returns an empty string.
  std::string GetLocale() const;

  void ForTestingSetLocaleWithJson(std::string const & jsonBuffer, std::string const & locale);

private:
  std::string GetTextById(std::string const & textId) const;
  std::string GetTextByIdTrimmed(std::string const & textId) const;
  std::string FormatNumber(std::string const & textId, uint32_t number) const;

  std::unique_ptr<platform::GetTextById> m_getCurLang;

  /// \brief Removes a terminal period (or CJK or Hindi equivalent) from a string
  /// @param s - String to be modified
  static void RemoveLastDot(std::string & s)
  {
    strings::EatSuffix(s, ".");
    strings::EatSuffix(s, "。");
    strings::EatSuffix(s, "।");
  }
};
/// Generates text message id about the distance of the notification. For example: "In 300 meters" [turn left].
std::string GetDistanceUntilTextId(uint32_t distanceUnits, measurement_utils::Units lengthUnits, bool allowOverflow);
/// Generates text message id about the distance of a place. For example: "300 meters" [away from something].
std::string GetDistanceFromTextId(uint32_t distanceUnits, measurement_utils::Units lengthUnits, bool allowOverflow);
/// Generates text message id for roundabouts.
/// For example: leave_the_roundabout or take_the_3_exit
std::string GetRoundaboutTextId(Notification const & notification);
/// Generates text message id for the finish of the route.
/// For example: destination or you_have_reached_the_destination
std::string GetYouArriveTextId(Notification const & notification);
/// Generates text message id about the direction of the notification. For example: Make a right
/// turn.
std::string GetDirectionTextId(Notification const & notification);
}  // namespace sound
}  // namespace turns
}  // namespace routing
