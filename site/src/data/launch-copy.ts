// Every word on the launch page lives here, so copy can change without touching layout or motion.
// Strings marked "html" may contain <em>, <strong> and <a>. The rest are plain text.

export const links = {
  testerForm: 'https://forms.gle/hqiTYhYL3wmnxMpZ8',
  quickstart: '/hawk-net/getting-started/quickstart/',
  docs: '/hawk-net/docs/',
  howItWorks: '/hawk-net/explainers/how-hawknet-works/',
  security: '/hawk-net/explainers/security-and-encryption/',
  benchmarks: '/hawk-net/explainers/benchmarks/',
  protocol: '/hawk-net/reference/wire-protocol/',
  github: 'https://github.com/FRC2713/hawk-net',
  relay: 'https://github.com/FRC2713/hawk-net/blob/main/android/relay/README.md',
  esp32: 'https://github.com/FRC2713/hawk-net/tree/main/firmware/esp32',
  ios: 'https://github.com/FRC2713/hawk-net/issues/23',
  llms: 'https://raw.githubusercontent.com/FRC2713/hawk-net/main/llms.txt',
} as const;

export const meta = {
  title: 'HawkNet — Offline Bluetooth Sync for FRC Scouting',
  description:
    'Free, open-source Bluetooth Low Energy mesh for FRC scouting. Sync reports from stands to pits with no Wi-Fi, cell service, or per-match QR codes.',
};

export const nav = { how: 'How it works', join: 'Join in', docs: 'Docs', github: 'GitHub' };

export const hero = {
  headline: ['Stands to', 'pits over', 'Bluetooth'],
  // html
  body: 'A free, open-source Bluetooth mesh for <em>FIRST</em>® Robotics Competition (FRC). Scouting reports hop device to device — no Wi-Fi, no cell data, no per-match QR.',
  primary: 'Join the Relay test',
  secondary: 'Add to your app',
  status: 'Alpha release',
  statusDetail: 'Works on Android 12+',
  counter: 'Devices with this report',
  hintMouse: 'Move your mouse across the arena — you’re the scout walking to the pits.',
  hintTouch: 'Watch the large phone — that’s a scout carrying reports to the pits.',
};

export const story = {
  headline: 'How one report crosses the venue',
  intro: 'Five steps from the bleachers to the pit table — and nobody ever taps a sync button.',
  steps: [
    { title: 'A scout hits submit', body: 'Match 42 is saved and locked right on the device with your team’s key. Nobody else can open it.' },
    { title: 'Nearby devices hear', body: 'Every HawkNet device sends a 12-byte Bluetooth hello summarizing its reports. When two don’t match, they connect and swap.' },
    { title: 'Other teams relay it', body: 'Nearby devices from other teams pass the locked report along — blind to what’s inside. Your devices return the favor.' },
    { title: 'A teammate walks out', body: 'Bluetooth won’t span an entire arena on its own, so the report hitches a ride in a pocket past the field toward the pits.' },
    { title: 'The pits unlock it', body: 'As soon as they walk near your pit display, the report jumps over and opens up — ready for match strategy.' },
  ],
};

export const privacy = {
  headline: 'Carried by all. Read by you.',
  zones: ['Your scout', 'Other teams’ devices', 'Your strategy lead'],
  body: 'Every report is sealed with AES-256-GCM before it leaves the device that created it. Other teams’ devices don’t have your key, and the 12-byte Bluetooth hello never includes your team number.',
  link: 'How the encryption works',
  noteStatic: 'Made-up match data, locked with real AES-256-GCM — the exact encryption HawkNet uses.',
  noteLive: 'These invented match reports are locked for real — your own browser just encrypted them with AES-256-GCM, the cipher HawkNet uses.',
};

export const speed = {
  headline: 'Timed in real seconds',
  intro: 'Seven Samsung tablets spread across rooms. Each timer stops when every tablet holds every report.',
  runs: [
    { label: '1 report', detail: 'From the farthest tablet to all seven', seconds: 4 },
    { label: '7 reports', detail: 'All seven tablets submit at once', seconds: 6 },
    { label: '50 reports', detail: 'Burst from the farthest tablet', seconds: 7 },
    { label: '140 reports', detail: 'Twenty per tablet, all at once', seconds: 28 },
  ],
  unit: 's',
  replay: 'Replay timers',
  caveat: 'Measured in our own multi-room test with seven tablets before the current alpha release — help us see how it performs at a real event.',
  link: 'Read the full benchmarks',
};

export const join = {
  headline: 'Four ways to jump in',
  relay: {
    status: 'Testers wanted',
    title: 'Have an Android 12+ phone?',
    body: 'Install HawkNet Relay on an Android 12+ phone or tablet to pass encrypted reports for nearby teams. It has no internet permission, holds no keys, and can’t read any data.',
    need: 'Google Play requires at least 12 testers opted in for 14 days in a row before we can list it publicly. The button below opens our sign-up form.',
    cta: 'Sign up to test',
    link: 'About HawkNet Relay',
    imageAlt: 'HawkNet Relay running on an Android phone, showing a red Relaying status card',
  },
  library: {
    status: 'Works today',
    title: 'Build it into your scouting app',
    body: 'Add our open-source Android 12+ library to your scouting app and start syncing reports over Bluetooth in a few lines of Kotlin — no server to host or maintain.',
    cta: 'Read the quickstart',
    link: 'Hand llms.txt to your AI coding tool',
  },
  esp32: {
    status: 'In progress',
    title: 'Build a $38 standalone relay',
    body: 'Designed as a no-soldering, battery-powered ESP32 box a team could leave in the stands or pits to keep the mesh connected without anyone’s phone. Help us bring it to life.',
    cta: 'Help build it',
  },
  port: {
    status: 'Open protocol',
    title: 'Bring it to iOS, laptops, or more',
    body: 'Because the protocol is open, laptops, pit displays, and custom gear could all join the same mesh. Solving iOS would bring every phone in the stands in — Apple blocks these 12 bytes today.',
    cta: 'Help solve iOS',
    link: 'Read the wire protocol',
    packetLabel: 'The 12-byte Bluetooth hello',
    packet: [
      { bytes: 1, name: 'Version & relay flags' },
      { bytes: 4, name: 'Random device ID' },
      { bytes: 7, name: 'Report fingerprint' },
    ],
  },
};

export const faq = {
  headline: 'Good questions',
  // answers are html
  items: [
    { q: 'Is Bluetooth allowed at FRC events?', a: 'FRC venue rules restrict Wi-Fi networks, not Bluetooth. Bluetooth Low Energy is the only radio HawkNet uses.' },
    { q: 'Does it work on iPhones or iPads?', a: 'Not yet. Apple doesn’t let apps broadcast the 12-byte Bluetooth hello our protocol uses. Solving it would let every phone in the stands help carry data — <a href="https://github.com/FRC2713/hawk-net/issues/23">help us design a way</a>.' },
    { q: 'Is HawkNet only for Android tablets?', a: 'No. The protocol is open to any Bluetooth Low Energy device — phones, tablets, laptops, pit displays, or microcontrollers. Today’s library and Relay app run on Android 12 and up, with more platforms open to build.' },
    { q: 'Can our team rely on it this season?', a: 'HawkNet is an alpha release (v1.0.0-alpha.3). Try it at practice first, keep your usual way of collecting reports as a backup, and tell us what you find so we can make it better.' },
    { q: 'Will HawkNet Relay drain my phone’s battery?', a: 'When unplugged, it pauses automatically below 20% battery by default, and you can adjust that limit. Join the test to help us see how it holds up over a full competition day.' },
    { q: 'How much does it cost?', a: 'Nothing. HawkNet is free and open source under the MIT license, with no accounts, subscriptions, or servers to pay for.' },
  ],
};

export const closing = {
  headline: 'One device bridges the gap',
  body: 'Every phone, tablet, or relay that joins adds another path from the stands to the pits — for every team in the building.',
  primary: 'Join the Relay test',
  secondary: 'Explore on GitHub',
};

export const footer = {
  credit: 'Built by Red Hawk Robotics, FRC Team 2713, in Melrose, Massachusetts.',
  license: 'Free & open source (MIT).',
};
