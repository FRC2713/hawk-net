import { defineConfig } from 'astro/config';
import starlight from '@astrojs/starlight';

export default defineConfig({
  site: 'https://frc2713.github.io',
  base: '/hawk-net',
  trailingSlash: 'always',
  integrations: [
    starlight({
      title: 'hawk-net',
      description:
        'A free, open-source, offline Bluetooth Low Energy mesh for FRC scouting that any BLE-capable device can join, built by Red Hawk Robotics (FRC Team 2713).',
      logo: {
        light: './src/assets/brand/wing-single-red.svg',
        dark: './src/assets/brand/wing-single-white.svg',
        alt: 'Red Hawk Robotics 2713 wing mark',
      },
      favicon: '/favicon.svg',
      social: [
        {
          icon: 'github',
          label: 'GitHub',
          href: 'https://github.com/FRC2713/hawk-net',
        },
      ],
      editLink: {
        baseUrl: 'https://github.com/FRC2713/hawk-net/edit/main/site/',
      },
      customCss: ['./src/styles/hawk-brand.css'],
      head: [
        {
          tag: 'meta',
          attrs: {
            property: 'og:type',
            content: 'website',
          },
        },
      ],
      sidebar: [
        {
          label: 'Start here',
          items: [
            { label: 'Overview', slug: 'docs' },
            { label: 'Android quickstart', slug: 'getting-started/quickstart' },
            { label: 'iPhone, iPad and Mac', slug: 'getting-started/apple' },
            { label: 'Modules overview', slug: 'getting-started/modules' },
          ],
        },
        {
          label: 'Explainers',
          items: [
            { label: 'How HawkNet works', slug: 'explainers/how-hawknet-works' },
            { label: 'Venue simulator', link: '/simulator/' },
            { label: 'Security and encryption', slug: 'explainers/security-and-encryption' },
            { label: 'Routing, Relay Buffer, and power', slug: 'explainers/routing-and-relay-buffer' },
            { label: 'Hardware benchmarks', slug: 'explainers/benchmarks' },
          ],
        },
        {
          label: 'Tutorials',
          items: [
            { label: 'Build an offline scouting app', slug: 'tutorials/scouting-app' },
            { label: 'Add status badge, inspector, and QR invites', slug: 'tutorials/compose-ui-and-qr' },
            { label: 'Run a background or Backbone Relay Peer', slug: 'tutorials/background-relay-service' },
            { label: 'Sync with a web backend and TBA', slug: 'tutorials/internet-bridge' },
          ],
        },
        {
          label: 'Examples',
          items: [
            { label: 'Integration recipes', slug: 'examples/recipes' },
          ],
        },
        {
          label: 'Reference',
          items: [
            { label: 'Android API', slug: 'reference/android-api' },
            { label: 'Wire protocol v1', slug: 'reference/wire-protocol' },
            { label: 'Conformance test vectors', slug: 'reference/conformance' },
            { label: 'Glossary', slug: 'reference/glossary' },
          ],
        },
      ],
    }),
  ],
});
