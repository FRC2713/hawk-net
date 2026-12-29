// Every word on the launch page lives here, so copy can change without touching layout or motion.
// Strings marked "html" may contain <em>, <strong> and <a>. The rest are plain text.

export const links = {
  testerForm: 'https://forms.gle/hqiTYhYL3wmnxMpZ8',
  quickstart: '/hawk-net/getting-started/quickstart/',
  docs: '/hawk-net/docs/',
  simulator: '/hawk-net/simulator/',
  howItWorks: '/hawk-net/explainers/how-hawknet-works/',
  security: '/hawk-net/explainers/security-and-encryption/',
  benchmarks: '/hawk-net/explainers/benchmarks/',
  github: 'https://github.com/FRC2713/hawk-net',
  relay: 'https://github.com/FRC2713/hawk-net/blob/main/android/relay/README.md',
  esp32: 'https://github.com/FRC2713/hawk-net/tree/main/firmware/esp32',
  apple: '/hawk-net/getting-started/apple/',
  appleSource: 'https://github.com/FRC2713/hawk-net/tree/main/apple',
  llms: 'https://raw.githubusercontent.com/FRC2713/hawk-net/main/llms.txt',
} as const;

export const meta = {
  title: 'HawkNet: Offline Bluetooth Sync for FRC Scouting',
  description:
    'Free, open-source Bluetooth syncing for FRC scouting. Reports hop from stands to pits with no Wi-Fi, cell service, or QR scanning after every match.',
};

export const nav = { how: 'How it works', simulator: 'Simulator', join: 'Join in', docs: 'Docs', github: 'GitHub' };

export const hero = {
  headline: ['Stands to', 'pits over', 'Bluetooth'],
  // html
  body: 'HawkNet is a free, open-source Android library for <em>FIRST</em>® Robotics Competition scouting apps. Reports hop between nearby devices over Bluetooth. No Wi-Fi, cell service or QR scans after each match.',
  primary: 'Test the Relay app',
  secondary: 'Add HawkNet to your app',
  status: 'Alpha release',
  statusDetail: 'Android 12+',
  apple: 'Try Apple support (experimental)',
  counter: 'Devices with this report',
  hintMouse: 'Move your mouse across the arena. You’re the scout walking to the pits.',
  hintTouch: 'The large phone is a scout carrying reports to the pits.',
};

export const story = {
  headline: 'How one report crosses the venue',
  intro: 'From the bleachers to the pit table in five steps, and nobody ever taps sync.',
  steps: [
    { title: 'A scout hits submit', body: 'Match 42 is saved and locked right on the device with your team’s key. Nobody else can open it.' },
    { title: 'Nearby devices spot it', body: 'Each device shares a 12-byte Bluetooth hello summarizing its reports. When two summaries differ, the devices compare reports and swap what’s missing.' },
    { title: 'Other teams pass it on', body: 'Other teams’ devices carry the locked report without being able to open it, and your devices do the same for them.' },
    { title: 'A teammate walks out', body: 'Bluetooth won’t span an entire arena on its own, so the report hitches a ride in a pocket past the field toward the pits.' },
    { title: 'The pits unlock it', body: 'When that teammate nears your pit display, the report transfers over and unlocks for your strategy team.' },
  ],
};

export const privacy = {
  headline: 'More teams. Better coverage. Still your data.',
  zones: ['Your scout', 'Other teams’ devices', 'Your strategy lead'],
  body: 'Each team that joins gives everyone’s reports more ways to reach the pits. Your app encrypts each report with AES-256-GCM before sending it. Other teams can pass it along, but only devices with your team’s key can read it.',
  link: 'How the encryption works',
  noteStatic: 'Made-up match data, scrambled with real AES-256-GCM, the same encryption HawkNet uses.',
  noteLive: 'Your browser just encrypted these invented match reports using AES-256-GCM, the same encryption HawkNet uses.',
};

export const speed = {
  headline: 'How fast reports spread in real time',
  intro: 'Seven Samsung tablets spread across rooms. Each timer stops when every tablet holds every report.',
  runs: [
    { label: '1 report', detail: 'From the farthest tablet to all seven', seconds: 4 },
    { label: '7 reports', detail: 'All seven tablets submit at once', seconds: 6 },
    { label: '50 reports', detail: 'Sent together from the farthest tablet', seconds: 7 },
    { label: '140 reports', detail: 'Twenty per tablet, all at once', seconds: 28 },
  ],
  unit: 's',
  replay: 'Replay timers',
  caveat: 'Measured in our own multi-room test before the current alpha release. We’d love your help seeing how it holds up at a real event.',
  link: 'Read the full benchmarks',
};

export const join = {
  headline: 'Four ways to jump in',
  relay: {
    status: 'Testers wanted',
    title: 'Carry reports with your Android phone',
    body: 'Install HawkNet Relay 1.0.7 on an Android 12+ phone or tablet to pass encrypted reports along for nearby teams. It has no internet permission, holds no team keys, and can’t read any data.',
    need: 'Google Play requires at least 12 testers opted in for 14 days in a row before we can list it publicly. The button below opens our sign-up form.',
    cta: 'Sign up to test',
    link: 'About HawkNet Relay',
    imageAlt: 'HawkNet Relay running on an Android phone, showing a red Relaying status card',
  },
  apple: {
    status: 'Experimental',
    title: 'Try HawkNet on iPhone, iPad or Mac',
    body: 'Build the Swift relay in Xcode. With just a Mac, you can send 35 encrypted reports from a simulated scout to the pit through a relay that can’t read them.',
    need: 'Have an iPhone or iPad? Help us test Bluetooth delivery with Android Relay 1.0.7, especially when the screen is locked.',
    cta: 'Apple setup guide',
    link: 'View Swift source',
    imageAlt: 'iPhone Simulator showing that the pit decrypted all 35 reports in the local relay test',
  },
  library: {
    status: 'Works today',
    title: 'Build it into your scouting app',
    body: 'Add our open-source Android 12+ library to your scouting app and sync reports over Bluetooth in a few lines of Kotlin, with no server to host.',
    cta: 'Read the quickstart',
    link: 'Hand llms.txt to your AI coding tool',
  },
  esp32: {
    status: 'In progress',
    title: 'Build a $38 relay box',
    body: 'A battery-powered relay built from an ESP32 board and about $38 in parts, with no soldering. Teams could leave one in the stands or pits to keep reports flowing without using anyone’s phone.',
    cta: 'Help build it',
  },
};

export const faq = {
  headline: 'Good questions',
  // answers are html
  items: [
    { q: 'Does our existing scouting app work with HawkNet?', a: `Your app needs built-in HawkNet support. Ask its maintainer or <a href="${links.quickstart}">add the library to your Android app</a>. Installing HawkNet Relay alone lets you carry encrypted reports, but it can’t pull data from your scouting app.` },
    { q: 'Does HawkNet work if we’re the only team using it?', a: 'Yes. Your devices can sync directly when they’re in Bluetooth range. A teammate carrying a synced tablet from the stands to the pits can bridge the gap.' },
    { q: 'What happens if nobody walks back to the pits?', a: 'Reports can still reach the pits through a chain of nearby devices. If there’s a gap, your scouting tablets keep their reports, but the pit team won’t see them until a device gets the data across.' },
    { q: 'Is Bluetooth allowed at FRC events?', a: 'FRC venue rules restrict Wi-Fi networks, not Bluetooth. Bluetooth Low Energy is the only radio HawkNet uses.' },
    { q: 'Does it work on iPhones or iPads?', a: 'You can <a href="/hawk-net/getting-started/apple/">build the experimental relay in Xcode</a> for iOS or iPadOS 16.2 and later. The local test passes in Simulator. We still need to verify Bluetooth delivery on real devices.' },
    { q: 'Can I try HawkNet without a phone?', a: 'Yes. On macOS 13 or later, build RelayMac in Xcode and select <strong>Run local test</strong>. All three devices run on your Mac. To test Bluetooth, you’ll need a second device running HawkNet.' },
    { q: 'Can our team rely on it this season?', a: 'The Android library is in alpha and Apple support is experimental. Try it at practice first, keep your usual way of collecting reports as a backup, and tell us what you find so we can make it better.' },
    { q: 'Will HawkNet Relay drain my phone’s battery?', a: 'On Android, the relay pauses below 20% battery by default when unplugged. You can adjust that limit. We haven’t measured battery use on Apple devices yet. Join the test to help us see how it holds up over a full competition day.' },
    { q: 'How much does it cost?', a: 'Nothing. HawkNet is free and open source under the MIT license, with no accounts, subscriptions, or servers to pay for.' },
  ],
};

export const closing = {
  headline: 'One device bridges the gap',
  body: 'Every device that joins adds another path from the stands to the pits for every team in the building.',
  primary: 'Test the Relay app',
  secondary: 'Explore on GitHub',
  simulator: 'Try the venue simulator',
};

export const footer = {
  credit: 'Built by Red Hawk Robotics, FRC Team 2713, in Melrose, Massachusetts.',
  license: 'Free & open source (MIT).',
};
