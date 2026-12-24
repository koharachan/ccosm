package app.organicmaps.widget.placepage;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 23)
public class PlacePhotosTest
{
  @Test
  public void commonsTitles()
  {
    final String page = "https://commons.wikimedia.org/wiki/";
    assertEquals("File:Mong Kok.jpg", PlacePhotos.getCommonsTitle("File:Mong_Kok.jpg"));
    assertEquals("File:旺角.jpg", PlacePhotos.getCommonsTitle(page + "File:%E6%97%BA%E8%A7%92.jpg"));
    assertEquals("Category:Mong Kok", PlacePhotos.getCommonsTitle(page + "Category:Mong_Kok#/media/File:A.jpg"));
    assertEquals("", PlacePhotos.getCommonsTitle(null));
  }

  @Test
  public void names() throws Exception
  {
    final JSONObject tags = new JSONObject("{\"name\":\"旺角 Mong Kok\",\"name:zh\":\"旺角\",\"operator\":\"MTR\"}");
    assertTrue(PlacePhotos.hasName(tags, "旺角"));
    assertFalse(PlacePhotos.hasName(tags, "MTR"));
  }
}
