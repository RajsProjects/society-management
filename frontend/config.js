/**
 * CivicLink / Samaaj runtime configuration.
 * Loaded synchronously before api.js (no build step required).
 *
 * Single source of truth for the deployed Render API base URL.
 * On localhost/loopback hosts (and file://), leaves window.SAMAAJ_API_BASE unset
 * so api.js retains local development discovery against localhost:8081/8080.
 * On Cloudflare Pages production, preview deployments, or custom domains,
 * directs API traffic to the Render backend unless already overridden.
 */
(function (global) {
  'use strict';

  const host = (global.location && global.location.hostname) || '';
  const isLocal =
    host === 'localhost' ||
    host === '127.0.0.1' ||
    host === '::1' ||
    host === '[::1]' ||
    host === '0.0.0.0' ||
    host === '';

  if (!isLocal && !global.SAMAAJ_API_BASE) {
    global.SAMAAJ_API_BASE = 'https://society-management-api-jys1.onrender.com/api/v1';
  }
})(window);
