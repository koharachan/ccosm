package app.organicmaps.sdk.sound;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;

import android.content.Context;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.json.JSONException;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;

@RunWith(RobolectricTestRunner.class)
public class VoicePackTest
{
  private static final String CONFIG = """
      {"format": 1, "id": "test", "name": "Test", "author": "Someone", "language": "zh-Hans",
       "lines": {"select": ["你好"], "arrive": ["到啦"]},
       "clips": {"右转。": "right.ogg", "在五百米后": "500.ogg", "五百米": "from500.ogg", "然后": "then.ogg",
                 "bad": "../../secret"}}""";

  private static InputStream zip(String... namesAndTexts) throws IOException
  {
    final ByteArrayOutputStream os = new ByteArrayOutputStream();
    try (ZipOutputStream zip = new ZipOutputStream(os))
    {
      for (int i = 0; i < namesAndTexts.length; i += 2)
      {
        zip.putNextEntry(new ZipEntry(namesAndTexts[i]));
        zip.write(namesAndTexts[i + 1].getBytes(StandardCharsets.UTF_8));
      }
    }
    return new ByteArrayInputStream(os.toByteArray());
  }

  @Test
  public void clips() throws JSONException
  {
    final VoicePack pack = VoicePack.parse(CONFIG);
    assertEquals(Arrays.asList("500.ogg", "right.ogg"), pack.findClips("在五百米后 右转。", false));
    assertEquals(Collections.emptyList(), pack.findClips("在五百米后 右转。 驶入到 长沙湾道", false));
    assertEquals(Arrays.asList("500.ogg", "right.ogg"), pack.findClips("在五百米后 右转。 驶入到 长沙湾道", true));
    assertEquals(Collections.emptyList(), pack.findClips("bad", false));
    assertEquals(Collections.emptyList(), pack.findClips("", true));
  }

  @Test
  public void lines() throws JSONException
  {
    final VoicePack pack = VoicePack.parse(CONFIG);
    assertEquals("你好", pack.getLine(VoicePack.Event.SELECT));
    assertEquals("到啦", pack.getLine(VoicePack.Event.ARRIVE));
    assertNull(pack.getLine(VoicePack.Event.START));
    assertThrows(JSONException.class, () -> VoicePack.parse("{\"id\": \"../x\"}"));
    assertThrows(JSONException.class, () -> VoicePack.parse("{\"id\": \"x\", \"format\": 2}"));
  }

  @Test
  public void builtIn() throws IOException, JSONException
  {
    final VoicePack pack = VoicePack.fromDirectory(new File("src/main/assets/voices/default-zh"));
    assertEquals(VoicePacks.BUILT_IN_ID, pack.id);
    assertEquals(3, pack.findClips("在五百米后 右转。 请走右侧2条车道。", false).size());
    assertEquals(1, pack.findClips("前方有测速摄像头，限速60", false).size());
    for (VoicePack.Event event : VoicePack.Event.values())
      assertFalse(pack.findClips(pack.getLine(event), false).isEmpty());
  }

  @Test
  public void importing() throws IOException
  {
    final Context context = RuntimeEnvironment.getApplication();
    final int count = VoicePacks.getAll(context).size();
    VoicePacks.importZip(context, zip("pack/voice.json", CONFIG, "pack/right.ogg", "x"));
    final VoicePack pack = VoicePacks.get(context, "test");
    assertNotNull(pack);
    assertFalse(pack.isBuiltIn());
    assertEquals(count + 1, VoicePacks.getAll(context).size());
    VoicePacks.remove(context, pack);
    assertEquals(count, VoicePacks.getAll(context).size());

    assertThrows(IOException.class, () -> VoicePacks.importZip(context, zip("../../evil", "x", "voice.json", CONFIG)));
    assertThrows(IOException.class, () -> VoicePacks.importZip(context, zip("readme.txt", "x")));
    assertThrows(IOException.class,
                 () -> VoicePacks.importZip(context, zip("voice.json", "{\"id\": \"default-zh\"}")));
    assertEquals(count, VoicePacks.getAll(context).size());
  }

  @Test
  public void numbers()
  {
    assertEquals("请走右侧两条车道，左起第2条，12条", VoiceSpeaker.fixNumbers("请走右侧2条车道，左起第2条，12条"));
  }
}
