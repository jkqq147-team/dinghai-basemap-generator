// SPDX-License-Identifier: LGPL-3.0-only
package app.dinghai;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.onthegomap.planetiler.Planetiler;
import com.onthegomap.planetiler.VectorTile;
import com.onthegomap.planetiler.config.Arguments;
import com.onthegomap.planetiler.geo.GeoUtils;
import com.onthegomap.planetiler.pmtiles.ReadablePmtiles;
import com.onthegomap.planetiler.util.Gzip;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.locationtech.jts.geom.Point;
import org.locationtech.jts.geom.Polygonal;

class SeaAreaLabelsTest {
  @Test
  void archivedTilesHaveOneInBoundsAnchorPerNamedAreaAndKeepTheSeamarkPolygons(@TempDir Path dir) throws Exception {
    // The compiler's previous tests never read rendered tiles: a point may be missing, duplicated
    // by overlapping tags or the tile-edge buffer, or rounded out of the App's [0, extent) range.
    Path input = Files.writeString(dir.resolve("seas.geojson"), """
      {"type":"FeatureCollection","features":[
        {"type":"Feature","properties":{"seamark:type":"sea_area","seamark:name":"Langelandsbælt",
          "seamark:national_name":" ","seamark:sea_area:category":"narrows"},
         "geometry":{"type":"Polygon","coordinates":[[[-0.2,0.05],[0.2,0.05],[0.2,0.15],[-0.2,0.15],[-0.2,0.05]]]}},
        {"type":"Feature","properties":{"seamark:type":"sea_area","place":"sea","natural":"bay",
          "name":"Two Tags Bay","name:zh":"測試灣","name:zh-Hans":"测试湾","seamark:national_name":"National Bay"},
         "geometry":{"type":"Polygon","coordinates":[[[-0.2,0.25],[0.1999,0.25],[0.1999,0.35],
           [-0.2,0.35],[-0.2,0.25]]]}},
        {"type":"Feature","properties":{"natural":"strait","name":"North Strait"},
         "geometry":{"type":"Polygon","coordinates":[[[-0.1,0.45],[0.3,0.45],[0.3,0.55],[-0.1,0.55],[-0.1,0.45]]]}},
        {"type":"Feature","properties":{"seamark:type":"sea_area","name":" ","seamark:sea_area:category":"reach"},
         "geometry":{"type":"Polygon","coordinates":[[[-0.2,0.65],[0.2,0.65],[0.2,0.75],[-0.2,0.75],[-0.2,0.65]]]}}
      ]}
      """);
    Path archive = dir.resolve("seas.pmtiles");
    Planetiler.create(Arguments.of("tmpdir", dir.resolve("scratch"), "threads", 2, "maxzoom", 14))
      .setProfile(new SeamapCompiler("osm", "land"))
      .addGeoJsonSource("osm", input)
      .overwriteOutput(archive)
      .run();

    var names = new HashMap<Integer, List<String>>();
    var areaSides = new HashMap<Integer, Set<String>>();
    try (var reader = ReadablePmtiles.newReadFromFile(archive); var tiles = reader.getAllTiles()) {
      while (tiles.hasNext()) {
        var tile = tiles.next();
        int scale = 1 << tile.coord().z();
        boolean east = tile.coord().x() >= scale / 2;
        for (var feature : VectorTile.decode(Gzip.gunzip(tile.bytes()))) {
          if ("seamark".equals(feature.layer())) {
            assertEquals("sea_area", feature.getTag("type"));
            assertInstanceOf(Polygonal.class, feature.geometry().decode());
            Object name = feature.getTag("name");
            String key = name != null && !name.toString().isBlank() ? name.toString()
              : feature.getString("seamark:sea_area:category");
            areaSides.computeIfAbsent(tile.coord().z(), z -> new HashSet<>()).add(key + (east ? " E" : " W"));
          } else if ("sea_area".equals(feature.layer())) {
            var point = assertInstanceOf(Point.class, feature.geometry().decode());
            assertTrue(point.getX() >= 0 && point.getX() < 256 && point.getY() >= 0 && point.getY() < 256,
              () -> "anchor outside owning tile " + tile.coord() + ": " + point);
            String name = feature.getString("name");
            names.computeIfAbsent(tile.coord().z(), z -> new ArrayList<>()).add(name);
            double longitude = GeoUtils.getWorldLon((tile.coord().x() + point.getX() / 256) / scale);
            double oneUnit = 360d / (scale * 4096);
            switch (name) {
              case "Langelandsbælt" -> {
                assertTrue(east, "an exactly shared edge belongs to its east tile");
                assertEquals(0, longitude, oneUnit);
                assertEquals("narrows", feature.getTag("category"));
                assertEquals("Langelandsbælt", feature.getTag("seamark:name"));
                assertTrue(!feature.tags().containsKey("seamark:national_name"),
                  "a blank national name would shadow the valid map label");
              }
              case "National Bay" -> {
                assertTrue(!east, "rounding must not push the west anchor outside its tile");
                assertEquals(-0.00005, longitude, oneUnit);
                assertEquals("bay", feature.getTag("category"));
                assertEquals("測試灣", feature.getTag("name:zh"));
                assertEquals("测试湾", feature.getTag("name:zh-Hans"));
                assertEquals("National Bay", feature.getTag("seamark:national_name"));
              }
              case "North Strait" -> assertEquals("strait", feature.getTag("category"));
              default -> throw new AssertionError("unexpected sea name: " + name);
            }
          }
        }
      }
    }
    assertEquals(Set.of(8, 9, 10, 11, 12, 13, 14), names.keySet());
    for (int z = 8; z <= 14; z++) {
      assertEquals(List.of("Langelandsbælt", "National Bay", "North Strait"), names.get(z).stream().sorted().toList(),
        "one name per named input area at z" + z);
      assertEquals(Set.of("narrows E", "narrows W", "Two Tags Bay E", "Two Tags Bay W", "reach E", "reach W"),
        areaSides.get(z), "existing named and unnamed seamark polygons span both sides at z" + z);
    }
  }
}
