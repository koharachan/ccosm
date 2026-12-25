package app.organicmaps.sdk.search;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.List;
import org.json.JSONException;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

@RunWith(RobolectricTestRunner.class)
public class OnlinePlaceTest
{
  private static final String PLACE =
      "{'properties':{'osm_type':'N','osm_id':1,'osm_key':'KEY','osm_value':'pharmacy','name':'萬寧 Mannings',"
          .replace("KEY", "amenity")
      + "'street':'廣東道','housenumber':'33','city':'香港','country':'中国'},"
      + "'geometry':{'coordinates':[114.1679508,22.3003096]}}";

  @Test
  public void parsesPlaces() throws JSONException
  {
    // The same object with another type is skipped, and places without names are named by their addresses.
    final String json = "{'features':[" + PLACE + "," + PLACE.replace("amenity", "shop") + ","
                        + PLACE.replace("'name':'萬寧 Mannings',", "").replace("'osm_id':1", "'osm_id':2") + "]}";
    final List<OnlinePlace> places = OnlinePlace.parse(json);
    assertEquals(2, places.size());

    final OnlinePlace place = places.get(0);
    assertEquals("node(1)", place.osmId());
    assertEquals("amenity", place.key());
    assertEquals(22.3003096, place.lat(), 1e-9);
    assertEquals(114.1679508, place.lon(), 1e-9);
    assertEquals("廣東道 33, 香港, 中国", place.getFullAddress());
    assertEquals("廣東道 33", places.get(1).name());
    assertEquals("香港, 中国", places.get(1).getFullAddress());

    assertTrue(place.hasName("萬寧"));
    assertFalse(place.hasName("屈臣氏"));
    assertFalse(place.hasName(""));
  }

  @Test
  public void mainTagIsFirst() throws JSONException
  {
    final OnlinePlace place = OnlinePlace.parse("{'features':[" + PLACE + "]}").get(0);
    final String[] tags =
        OnlineSearch.parseTags("{'elements':[{'tags':{'amenity':'pharmacy','phone':'+852 1'}}]}", place);
    assertArrayEquals(new String[] {"amenity", "pharmacy", "phone", "+852 1"}, tags);
    assertEquals(2, OnlineSearch.parseTags("{'elements':[]}", place).length);
  }

  @Test(expected = JSONException.class)
  public void rejectsWrongResponse() throws JSONException
  {
    OnlinePlace.parse("<html>");
  }
}
