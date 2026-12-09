/**
 * voice module (docs/APPS_PLAN.md §6.5): text-to-speech clips from a phrase catalog with non-PII parameters (cached and shared),
 * worker-scoped clips of free text (encrypted, erased with the worker, behind `voice_assist` consent), listen playlists for
 * `/v1/me/schemes`, and spoken questions transcribed by the ml-worker and matched to a small intent set.
 */
package org.bocw.platform.voice
