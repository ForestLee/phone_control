# Local Leaflet assets

These files are downloaded from `https://unpkg.com/leaflet@1.9.3/dist/` (verified
reachable in CN; the Folium default `cdn.jsdelivr.net` is not).

Files:
  leaflet.js                 - Leaflet core library
  leaflet.css                - Leaflet core styles
  images/marker-icon.png     - Default marker icon (1x)
  images/marker-icon-2x.png  - Default marker icon (2x, retina)
  images/marker-shadow.png   - Default marker shadow
  images/layers.png          - Layer control icon (1x)
  images/layers-2x.png       - Layer control icon (2x, retina)

`map.py` uses these via `file://` URLs and overrides `L.Icon.Default` to point
at the local marker icons. Map tiles come from AutoNavi (Gaode) instead of
OpenStreetMap, since `tile.openstreetmap.org` is unreachable on some networks.
