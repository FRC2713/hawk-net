# Sim Studio branding record

Sim Studio follows the Red Hawk Robotics (FRC Team 2713) brand guidelines from `FRC2713/hawk-brand`.

- **Consumed `hawk-brand` revision:** `e8dfbb0be2c81c817b37b7c811f72ed3ae2a3161`
- **Fonts (self-hosted in `fonts/`, with licenses):** Barlow 600 and 700 italic, SF Sports Night for display titles, Barlow Condensed 700 italic fallback, Open Sans 400 and 600, Roboto Mono 400 and 700.
- **Logos (unmodified):** `2713-white.svg` in the red header at 32 px with 16 px clear space on flat True Red; `wing-single-red.svg` as the tab icon.
- **Colors:** only the palette in `brand/tokens.json`. There is one light theme, with a Charcoal playback bar.
- **Angled cut:** the Charcoal end of the header leans 10° right.

## Adaptations

- On the map, True Red means a subscriber has the followed Record, and Light Teal means a non-subscriber is carrying it. Each state also differs in size, fill or outline, and the map key names all of them, so color never works alone. Teal marks have a Charcoal outline because teal on white is only 2.0:1.
- Red arrows are the route to a subscriber; the wide teal line is the part someone walked. Both are named in the key.
- Cool Grey 7 is used for hairlines and idle Peers (with a Charcoal outline), never for text.
- Large venues use a density grid with a text key. Grid opacity shows relative counts. Selected Channel members and Record carriers retain their individual symbols. The generated tokens stylesheet uses local font paths.
