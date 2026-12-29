// Every word on the simulator page. Strings with {phones}, {count}, {total} or {time} are filled in by the page.

export const meta = {
  title: 'HawkNet: Venue simulator',
  description: 'Slide to add Relay phones at an FRC event and watch encrypted scouting reports hop from the stands to the pits over Bluetooth.',
};

export const head = {
  headline: 'Watch the crowd carry reports',
  intro: 'A match just ended and eight scouts submitted their reports. Pick how many people in the building run HawkNet Relay.',
};

export const controls = {
  slider: 'People running Relay',
  sliderValue: '{phones} Relay phones',
  play: 'Play',
  pause: 'Pause',
  replay: 'Replay',
  timeline: 'Time since the match ended',
};

export const board = {
  count: 'reports in the pits',
  clock: 'since the match ended',
  teams: 'Select a team to trace its route',
  team: 'Team {team}',
  waiting: 'On the way',
  // Read out when a run ends
  done: 'With {phones} Relay phones, {count} of {total} reports reached the pits by {time} after the match.',
};

export const areas = { stands: 'Stands', field: 'Field', food: 'Food', pits: 'Pits' };

export const legend = {
  relay: 'Relay phone',
  team: 'Team device',
  carrying: 'Carrying a report',
  arrived: 'Reached the pits',
};

export const noScript = 'Turn on JavaScript to play the venue map. The results table below works without it.';

export const results = {
  headline: 'Every extra phone helps',
  body: 'We ran 40 simulations per crowd size, three matches each, for 960 reports per row. The table shows how many reached the pits within two and four simulated minutes.',
  phones: 'Relay phones',
  within2: 'In the pits within 2 minutes',
  within4: 'Within 4 minutes',
};

export const method = {
  headline: 'How this simulation works',
  items: [
    { title: 'Real HawkNet code', body: 'Every phone runs HawkNet’s real routing code. Relay phones belong to no team and pass locked reports they can’t read, while only each team’s devices can open them.' },
    { title: 'Estimated radio', body: 'Bluetooth range and signal loss are estimates. Use this page to compare crowd sizes, not to predict exact delivery times at a real competition.' },
    { title: 'Typical match shown', body: 'The map replays the match closest to the average across all crowd sizes, with eight teams sending reports from the stands to their own pits.' },
  ],
  link: 'Read the simulation notes',
  href: 'https://github.com/FRC2713/hawk-net/blob/main/docs/simulation.md',
};

export const closing = {
  headline: 'Be one of those phones',
  body: 'HawkNet Relay is an alpha app for Android 12 and up, and every tester helps every team.',
  primary: 'Sign up as a tester',
  secondary: 'Back to HawkNet',
};
