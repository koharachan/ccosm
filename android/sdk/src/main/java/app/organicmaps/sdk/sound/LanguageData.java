package app.organicmaps.sdk.sound;

import android.speech.tts.TextToSpeech;
import java.util.Locale;

/**
 * {@code LanguageData} describes single voice language managed by {@link TtsPlayer}.
 * Supported languages are listed in {@code strings-tts.xml} file, for details see comments there.
 */
public class LanguageData
{
  static class NotAvailableException extends Exception
  {
    NotAvailableException(Locale locale)
    {
      super("Locale \"" + locale + "\" is not supported by current TTS engine");
    }
  }

  public final Locale locale;
  public final String name;
  public final String internalCode;
  public final boolean downloaded;

  /// For voices which don't depend on the system.
  LanguageData(String line, String name)
  {
    this.name = name;
    final String[] parts = line.split(":");
    final String[] codes = parts[0].split("-");
    internalCode = parts.length > 1 ? parts[1] : codes[0];
    locale = new Locale(codes[0], codes.length > 1 ? codes[1] : "");
    downloaded = true;
  }

  LanguageData(String line, String name, TextToSpeech tts) throws NotAvailableException, IllegalArgumentException
  {
    this.name = name;

    String[] parts = line.split(":");
    String code = (parts.length > 1 ? parts[1] : null);

    parts = parts[0].split("-");
    String language = parts[0];
    internalCode = (code == null ? language : code);

    String country = (parts.length > 1 ? parts[1] : "");
    Locale locale = new Locale(language, country);

    // tts.isLanguageAvailable() may throw IllegalArgumentException if the TTS is corrupted internally.
    int status = tts.isLanguageAvailable(locale);
    // Some Chinese engines know only the language without a country.
    if (status < TextToSpeech.LANG_AVAILABLE && "zh-Hans".equals(internalCode))
    {
      final int statusWithoutCountry = tts.isLanguageAvailable(Locale.CHINESE);
      if (statusWithoutCountry > status)
      {
        status = statusWithoutCountry;
        locale = Locale.CHINESE;
      }
    }
    if (status < TextToSpeech.LANG_MISSING_DATA)
      throw new NotAvailableException(locale);

    this.locale = locale;
    downloaded = (status >= TextToSpeech.LANG_AVAILABLE);
  }

  boolean matchesLocale(Locale locale)
  {
    String lang = locale.getLanguage();
    if (!lang.equals(this.locale.getLanguage()))
      return false;

    if ("zh".equals(lang) && "zh-Hant".equals(internalCode))
    {
      // Chinese is a special case
      String country = locale.getCountry();
      return "TW".equals(country) || "MO".equals(country) || "HK".equals(country);
    }

    return true;
  }

  boolean matchesInternalCode(String internalCode)
  {
    return this.internalCode.equals(internalCode);
  }

  @Override
  public String toString()
  {
    return name + ": " + locale + ", internal: " + internalCode + (downloaded ? " - " : " - NOT ") + "downloaded";
  }
}
