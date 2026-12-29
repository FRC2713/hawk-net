// Every word on the simulator page. Strings with {phones}, {count}, {total} or {time} are filled in by the page.

export const meta = {
  title: 'HawkNet venue simulator',
  description: 'Add phones to a simulated FRC event and watch scouting reports travel from the stands to the pits.',
};

export const head = {
  headline: 'Add phones. Watch reports move.',
  intro: 'A match just ended and eight scouts hit submit. Choose how many people around the venue are running HawkNet Relay.',
};

export const controls = {
  slider: 'People running Relay',
  sliderValue: '{phones} Relay phones',
  play: 'Play',
  pause: 'Pause',
  replay: 'Play again',
  timeline: 'Time since the match ended',
};

export const board = {
  count: 'reports in the pits',
  clock: 'since the match ended',
  teams: 'Pick a team to trace its report',
  team: 'Team {team}',
  waiting: 'On the way',
  // Read out when a run ends
  done: 'With {phones} Relay phones, {count} of {total} reports were in the pits {time} after the match.',
};

export const areas = { stands: 'Stands', field: 'Field', food: 'Food', pits: 'Pits' };

export const legend = {
  relay: 'Relay phone',
  team: 'Team device',
  carrying: 'Carrying a report',
  arrived: 'Report arrived',
};

export const noScript = 'Turn on JavaScript to run the simulator. The results below work without it.';

export const results = {
  headline: 'More phones, faster reports',
  body: 'We ran this venue 40 times for each crowd size. This is how many reports reached the pits within two simulated minutes.',
  phones: 'Relay phones',
  within2: 'In the pits within 2 minutes',
  within4: 'Within 4 minutes',
};

export const method = {
  headline: 'What’s under the hood',
  items: [
    { title: 'Real routing', body: 'Every phone in the simulator runs HawkNet’s own code for choosing who to sync with and what to pass along.' },
    { title: 'Estimated radio', body: 'Range and signal loss are estimates. Compare one crowd with another here, and expect times in a real arena to differ.' },
    { title: 'A typical run', body: 'The run you’re watching is the one closest to the average of all 40.' },
  ],
  link: 'Read how the simulator works',
  href: 'https://github.com/FRC2713/hawk-net/blob/main/docs/simulation.md',
};

export const closing = {
  headline: 'Be one of the phones',
  body: 'HawkNet Relay runs on Android 12 and up. It’s in alpha, and we need testers.',
  primary: 'Sign up as a tester',
  secondary: 'Back to HawkNet',
};
