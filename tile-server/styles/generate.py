#!/usr/bin/env python3
"""生成日间和夜间 MapLibre 样式（OpenMapTiles 格式的瓦片，中文地名优先）。

用法：./generate.py --url https://tiles.example.com --source planet --output /srv/tiles/assets/styles
"""

import argparse
import json
from pathlib import Path

DAY = {
    "land": "#f4f3ef", "water": "#a9d3f2", "water_text": "#3f78a8", "park": "#cfe8c0", "wood": "#c4e0b4",
    "grass": "#dcedcb", "sand": "#f5ebc8", "residential": "#eeece6", "industrial": "#e9e8ee", "hospital": "#fbe7e6",
    "school": "#f3eeda", "building": "#e3e0d9", "building_line": "#d2cec5", "motorway": "#f7a94b",
    "motorway_line": "#dd8620", "trunk": "#fbc766", "trunk_line": "#e0a238", "primary": "#fde08a",
    "primary_line": "#dfbd55", "road": "#ffffff", "road_line": "#d5d2ca", "path": "#c9c3b5", "rail": "#a9a9ad",
    "boundary": "#9a8fa8", "text": "#333333", "text_minor": "#666666", "halo": "#ffffff", "poi": "#5c6470",
    "shield": "#2f8f5b",
}
NIGHT = {
    "land": "#1b2028", "water": "#12304a", "water_text": "#6fa3cf", "park": "#1f3327", "wood": "#1c2f24",
    "grass": "#212f28", "sand": "#33302a", "residential": "#1f242d", "industrial": "#23262f", "hospital": "#33262a",
    "school": "#2d2b27", "building": "#2a303a", "building_line": "#39404c", "motorway": "#a8692a",
    "motorway_line": "#6f4317", "trunk": "#96702f", "trunk_line": "#5f461c", "primary": "#75653a",
    "primary_line": "#4a4024", "road": "#3f4754", "road_line": "#2a303a", "path": "#4c5360", "rail": "#5b616c",
    "boundary": "#7d728c", "text": "#e8eaed", "text_minor": "#aab1bb", "halo": "#1b2028", "poi": "#aab1bb",
    "shield": "#2a7a4f",
}

REGULAR = ["Noto Sans SC Regular"]
BOLD = ["Noto Sans SC Bold"]
NAME = ["coalesce", ["get", "name:zh-Hans"], ["get", "name:zh"], ["get", "name"]]

# 名称、道路等级、最小级别、各级别的宽度。先画的在下面。
ROADS = [
    ("service", ["service", "track"], 14, [14, 1, 16, 4, 20, 24]),
    ("minor", ["minor", "busway"], 12, [12, 0.5, 14, 2.5, 16, 8, 20, 40]),
    ("tertiary", ["tertiary"], 11, [11, 0.8, 14, 4, 16, 11, 20, 52]),
    ("secondary", ["secondary"], 9, [9, 0.8, 14, 5, 16, 13, 20, 60]),
    ("primary", ["primary"], 7, [7, 0.7, 12, 3, 14, 6, 16, 15, 20, 68]),
    ("trunk", ["trunk"], 5, [5, 0.6, 10, 2, 14, 7, 16, 16, 20, 72]),
    ("motorway", ["motorway"], 4, [4, 0.6, 10, 2.5, 14, 8, 16, 18, 20, 76]),
]

# 分类和 Maki 图标，数字小的先显示。
POI_ICONS = {
    "railway": "rail", "bus": "bus", "airport": "airport", "hospital": "hospital", "fuel": "fuel",
    "charging_station": "charging-station", "parking": "parking", "school": "school", "college": "college",
    "police": "police", "bank": "bank", "restaurant": "restaurant", "fast_food": "fast-food", "cafe": "cafe",
    "grocery": "grocery", "shop": "shop", "lodging": "lodging", "pharmacy": "pharmacy", "toilets": "toilet",
    "park": "park", "museum": "museum", "attraction": "attraction", "cinema": "cinema", "library": "library",
    "town_hall": "town-hall", "post": "post", "swimming": "swimming", "stadium": "stadium",
}


def by_zoom(stops):
    return ["interpolate", ["exponential", 1.5], ["zoom"], *stops]


def fill(name, layer, color, condition=None, min_zoom=None, opacity=1):
    res = {"id": name, "type": "fill", "source": "map", "source-layer": layer,
           "paint": {"fill-color": color, "fill-opacity": opacity}}
    if condition:
        res["filter"] = condition
    if min_zoom:
        res["minzoom"] = min_zoom
    return res


def has(key, *values):
    return ["match", ["get", key], list(values), True, False]


def lines(colors):
    """隧道、地面道路和桥梁分别绘制，每组都先画边线。"""
    res = []
    for level in ("tunnel", "ground", "bridge"):
        on_level = has("brunnel", level) if level != "ground" else ["!", has("brunnel", "tunnel", "bridge")]
        paths = {"id": f"path-{level}", "type": "line", "source": "map", "source-layer": "transportation", "minzoom": 14,
                 "filter": ["all", on_level, has("class", "path")],
                 "paint": {"line-color": colors["path"], "line-width": by_zoom([14, 0.8, 20, 6]),
                           "line-dasharray": [2, 1]}}
        rail = {"id": f"rail-{level}", "type": "line", "source": "map", "source-layer": "transportation", "minzoom": 9,
                "filter": ["all", on_level, has("class", "rail", "transit")],
                "paint": {"line-color": colors["rail"], "line-width": by_zoom([9, 0.5, 14, 1.5, 20, 5]),
                          "line-opacity": 0.5 if level == "tunnel" else 1}}
        res += [paths, rail]
        for kind in ("line", "fill"):
            for name, classes, min_zoom, width in ROADS:
                color = colors.get(name, colors["road"])
                border = colors.get(f"{name}_line", colors["road_line"])
                layer = {"id": f"{name}-{level}-{kind}", "type": "line", "source": "map",
                         "source-layer": "transportation", "minzoom": min_zoom,
                         "filter": ["all", on_level, has("class", *classes), ["==", ["geometry-type"], "LineString"]],
                         "layout": {"line-cap": "butt" if level == "bridge" and kind == "line" else "round",
                                    "line-join": "round"}}
                if kind == "line":
                    # 边线画在道路两侧。
                    layer["paint"] = {"line-color": border, "line-width": 1, "line-gap-width": by_zoom(width)}
                    if level == "tunnel":
                        layer["paint"]["line-dasharray"] = [3, 2]
                    layer["minzoom"] = max(min_zoom, 11)
                    layer["layout"]["line-cap"] = "butt"
                else:
                    layer["paint"] = {"line-color": color, "line-width": by_zoom(width),
                                      "line-opacity": 0.5 if level == "tunnel" else 1}
                res.append(layer)
    return res


def text(name, layer, colors, size, condition=None, font=REGULAR, color="text", min_zoom=0, max_zoom=24, layout=None):
    res = {"id": name, "type": "symbol", "source": "map", "source-layer": layer, "minzoom": min_zoom,
           "maxzoom": max_zoom,
           "layout": {"text-field": NAME, "text-font": font, "text-size": size, "text-max-width": 8, **(layout or {})},
           "paint": {"text-color": colors[color], "text-halo-color": colors["halo"], "text-halo-width": 1.5}}
    if condition:
        res["filter"] = condition
    return res


def labels(colors):
    along = {"symbol-placement": "line", "symbol-spacing": 350, "text-max-angle": 30}
    poi_layout = {"icon-image": ["match", ["get", "class"], *sum(([k, v] for k, v in POI_ICONS.items()), []), "marker"],
                  "text-anchor": "top", "text-offset": [0, 0.8], "text-optional": True,
                  "symbol-sort-key": ["get", "rank"]}
    pois = [text(f"poi-{zoom}", "poi", colors, 11, ["all", ["has", "name"], [">", ["get", "rank"], min_rank],
                                                     ["<=", ["get", "rank"], max_rank]],
                 color="poi", min_zoom=zoom, layout=poi_layout)
            for zoom, min_rank, max_rank in ((14, 0, 7), (15, 7, 20), (16, 20, 10000))]
    for layer in pois:
        layer["paint"]["icon-color"] = colors["poi"]
    shield = {"id": "road-number", "type": "symbol", "source": "map", "source-layer": "transportation_name",
              "minzoom": 7, "filter": ["all", ["has", "ref"], has("class", "motorway", "trunk", "primary"),
                                       ["<=", ["get", "ref_length"], 6]],
              "layout": {"symbol-placement": ["step", ["zoom"], "point", 11, "line"], "symbol-spacing": 400,
                         "text-field": ["get", "ref"], "text-font": BOLD, "text-size": 10,
                         "text-rotation-alignment": "viewport"},
              "paint": {"text-color": "#ffffff", "text-halo-color": colors["shield"], "text-halo-width": 3}}
    return [
        text("water-line-name", "waterway", colors, 11, ["has", "name"], color="water_text", min_zoom=12, layout=along),
        text("water-name", "water_name", colors, 12, color="water_text"),
        text("housenumber", "housenumber", colors, 10, color="text_minor", min_zoom=17,
             layout={"text-field": ["get", "housenumber"]}),
        *reversed(pois),
        text("road-name-minor", "transportation_name", colors, 11, has("class", "minor", "service", "path", "track"),
             color="text_minor", min_zoom=15, layout=along),
        text("road-name", "transportation_name", colors, by_zoom([12, 11, 18, 16]),
             has("class", "motorway", "trunk", "primary", "secondary", "tertiary"), min_zoom=12, layout=along),
        shield,
        text("place-small", "place", colors, 12,
             has("class", "suburb", "quarter", "neighbourhood", "village", "hamlet", "island"), color="text_minor",
             min_zoom=11),
        text("place-town", "place", colors, by_zoom([8, 11, 14, 16]), has("class", "town"), min_zoom=8, max_zoom=16),
        text("place-city", "place", colors, by_zoom([4, 11, 12, 20]), has("class", "city"), font=BOLD, min_zoom=4,
             max_zoom=15, layout={"symbol-sort-key": ["get", "rank"]}),
        text("place-state", "place", colors, 12, has("class", "state", "province"), color="text_minor", min_zoom=4,
             max_zoom=8),
        text("place-country", "place", colors, by_zoom([1, 10, 6, 17]), has("class", "country"), font=BOLD, max_zoom=8),
    ]


def make_style(name, colors, url, source):
    landcover = {"wood": colors["wood"], "grass": colors["grass"], "sand": colors["sand"]}
    landuse = {"residential": ["residential", "suburb", "quarter", "neighbourhood"],
               "industrial": ["industrial", "commercial", "retail", "railway"], "hospital": ["hospital"],
               "school": ["school", "university", "college", "kindergarten"], "park": ["pitch", "stadium", "zoo"]}
    building = {"id": "building-3d", "type": "fill-extrusion", "source": "map", "source-layer": "building",
                "minzoom": 15, "filter": ["!=", ["get", "hide_3d"], True],
                "paint": {"fill-extrusion-color": colors["building"], "fill-extrusion-opacity": 0.8,
                          "fill-extrusion-height": ["coalesce", ["get", "render_height"], 5],
                          "fill-extrusion-base": ["coalesce", ["get", "render_min_height"], 0]}}
    flat_building = fill("building", "building", colors["building"], min_zoom=13)
    flat_building["maxzoom"] = 15
    flat_building["paint"]["fill-outline-color"] = colors["building_line"]
    waterway = {"id": "waterway", "type": "line", "source": "map", "source-layer": "waterway", "minzoom": 8,
                "filter": ["!", has("brunnel", "tunnel")],
                "paint": {"line-color": colors["water"], "line-width": by_zoom([8, 0.5, 14, 2, 20, 10])}}
    boundary = {"id": "boundary", "type": "line", "source": "map", "source-layer": "boundary",
                "filter": ["all", ["<=", ["get", "admin_level"], 4], ["!=", ["get", "maritime"], 1]],
                "paint": {"line-color": colors["boundary"], "line-dasharray": [4, 2],
                          "line-width": ["match", ["get", "admin_level"], 2, 1.5, 0.8]}}
    return {
        "version": 8,
        "name": name,
        "metadata": {"license": "Apache-2.0"},
        "glyphs": f"{url}/fonts/{{fontstack}}/{{range}}.pbf",
        "sprite": f"{url}/sprites/maki",
        "sources": {"map": {"type": "vector", "url": f"{url}/{source}.json"}},
        "layers": [
            {"id": "background", "type": "background", "paint": {"background-color": colors["land"]}},
            *(fill(f"landcover-{k}", "landcover", v, has("class", k), opacity=0.7) for k, v in landcover.items()),
            *(fill(f"landuse-{k}", "landuse", colors[k], has("class", *v)) for k, v in landuse.items()),
            fill("park", "park", colors["park"], opacity=0.6),
            fill("water", "water", colors["water"], ["!", has("brunnel", "tunnel")]),
            waterway,
            flat_building,
            *lines(colors),
            boundary,
            building,
            *labels(colors),
        ],
    }


def dump(style):
    """每个图层占一行，方便比较改动。"""
    layers = ",\n".join("    " + json.dumps(layer, ensure_ascii=False) for layer in style["layers"])
    rest = {key: value for key, value in style.items() if key != "layers"}
    return json.dumps(rest, ensure_ascii=False, indent=2)[:-2] + ',\n  "layers": [\n' + layers + "\n  ]\n}\n"


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--url", default="http://localhost:8080", help="公开地址")
    parser.add_argument("--source", default="planet", help="config.toml 中的来源名称")
    parser.add_argument("--output", type=Path, default=Path(__file__).parent)
    args = parser.parse_args()
    args.output.mkdir(parents=True, exist_ok=True)
    for name, title, colors in (("day", "导航日间", DAY), ("night", "导航夜间", NIGHT)):
        style = make_style(title, colors, args.url.rstrip("/"), args.source)
        (args.output / f"{name}.json").write_text(dump(style), encoding="utf-8")


if __name__ == "__main__":
    main()
