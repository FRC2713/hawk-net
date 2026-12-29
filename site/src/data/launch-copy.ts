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
  title: 'HawkNet: offline Bluetooth mesh for FRC scouting',
  description:
    'A free, open-source Bluetooth mesh that carries FRC scouting reports from the stands to the pits with no Wi-Fi, no cell service, and no QR codes after every match.',
};

export const nav = { how: 'How it works', join: 'Get involved', docs: 'Docs', github: 'GitHub' };

export const hero = {
  headline: ['The crowd', 'is the', 'network'],
  // html
  body: 'HawkNet is a free, open-source Bluetooth mesh for scouting at <em>FIRST</em>® Robotics Competition (FRC) events. Reports hop from device to device until they reach your team.',
  primary: 'Help test the app',
  secondary: 'Add it to your app',
  status: 'Early pre-release',
  statusDetail: 'Works on Android 12+',
  counter: 'Devices with the report',
  hintMouse: 'Move your cursor through the arena. You are a phone in someone’s pocket.',
  hintTouch: 'The big phone is a scout walking to the pits.',
};

export const story = {
  headline: 'Follow one report to the pits',
  intro: 'Keep scrolling. Nobody in this story presses sync.',
  steps: [
    { title: 'A scout taps submit', body: 'The report locks with a key only your team has.' },
    { title: 'Nearby devices notice', body: 'Each one broadcasts a 12-byte hello that sums up the reports it holds. When two don’t match, they connect.' },
    { title: 'Other teams pass it on', body: 'Their devices carry your report without being able to open it. Yours do the same for them.' },
    { title: 'Someone walks to the pits', body: 'The stands and the pits are too far apart for Bluetooth, so the report rides along in a pocket.' },
    { title: 'Strategy has it', body: 'The pit display comes into range, picks up the report, and unlocks it.' },
  ],
};

export const privacy = {
  headline: 'Everyone carries it. Only your team reads it.',
  zones: ['Your scout', 'Everyone else’s devices', 'Your strategy lead'],
  body: 'Reports are encrypted before they leave the device that made them. Phones that pass them along hold no key, and nothing they broadcast includes your team number.',
  link: 'How the encryption works',
  noteStatic: 'The scrambled text is real AES-256-GCM output, the cipher HawkNet uses.',
  noteLive: 'The scrambled text is real. Your browser just encrypted these sample reports with AES-256-GCM, the cipher HawkNet uses.',
};

export const speed = {
  headline: 'These clocks run in real time',
  intro: 'Seven Samsung tablets spread across rooms. Each clock stops when every tablet has every report.',
  runs: [
    { label: '1 report', detail: 'Sent from the farthest tablet', seconds: 4 },
    { label: '7 reports', detail: 'All seven tablets submit at once', seconds: 6 },
    { label: '50 reports', detail: 'Sent from the farthest tablet', seconds: 7 },
    { label: '140 reports', detail: 'Twenty from every tablet at once', seconds: 28 },
  ],
  unit: 's',
  replay: 'Run it again',
  caveat: 'These are our own tests from before the current pre-release. HawkNet hasn’t run at a full competition yet.',
  link: 'See the benchmarks',
};

export const join = {
  headline: 'Pick your way in',
  relay: {
    status: 'Testers wanted',
    title: 'Got an Android phone?',
    body: 'Install HawkNet Relay and your phone carries encrypted reports for every team nearby. It has no internet permission and can’t read any team’s data.',
    need: 'Google Play needs 12 testers opted in for 14 days in a row before we can list it publicly.',
    cta: 'Sign up to test',
    link: 'What Relay does',
    imageAlt: 'HawkNet Relay running on an Android phone, showing a red Relaying status card',
  },
  library: {
    status: 'Working today',
    title: 'Building a scouting app?',
    body: 'Add the Android library to your Android 12+ app and publish your first report in a few lines.',
    cta: 'Open the quickstart',
    link: 'Give llms.txt to your AI assistant',
  },
  esp32: {
    status: 'In progress',
    title: 'Like hardware?',
    body: 'We’re building a battery-powered relay from about $38 in parts, with no soldering. It passes its software tests but hasn’t run on a real board with real tablets yet.',
    cta: 'See the build',
  },
  port: {
    status: 'Help wanted',
    title: 'Know iOS, laptops, or something stranger?',
    body: 'HawkNet is an open protocol, so any device with Bluetooth Low Energy could join. iPhones can’t yet, because Apple doesn’t let apps broadcast the 12 bytes below.',
    cta: 'Help solve iOS',
    link: 'Read the protocol',
    packetLabel: 'The whole hello, 12 bytes',
    packet: [
      { bytes: 1, name: 'Version and flags' },
      { bytes: 4, name: 'Random device ID' },
      { bytes: 7, name: 'Fingerprint of its reports' },
    ],
  },
};

export const faq = {
  headline: 'Fair questions',
  // answers are html
  items: [
    { q: 'Is this allowed at events?', a: 'FRC venue rules restrict Wi-Fi, not Bluetooth. Bluetooth is the only radio HawkNet uses.' },
    { q: 'Does it work on iPhones?', a: 'Not yet. Apple doesn’t let apps advertise the way our protocol needs. <a href="https://github.com/FRC2713/hawk-net/issues/23">Help us find a way</a>.' },
    { q: 'What will Relay do to my battery?', a: 'It pauses below 20% unless you’re plugged in, and you can change that limit. We need testers to tell us how it does over a full day.' },
    { q: 'Can we use it this season?', a: 'Try it at practice first. It’s an early pre-release, so keep a backup way to collect reports.' },
    { q: 'What does it cost?', a: 'Nothing. It’s open source under the MIT license.' },
  ],
};

export const closing = {
  headline: 'One more phone helps every team',
  body: 'Every device that joins is another path from the stands to the pits.',
  primary: 'Help test the app',
  secondary: 'Star it on GitHub',
};

export const footer = {
  credit: 'Built by Red Hawk Robotics, FRC Team 2713, in Melrose, Massachusetts.',
  license: 'MIT licensed.',
};
