// Chrome's background: a service worker, which loads the linked script itself.
// Firefox reads `background.scripts` instead and never loads this file.
importScripts("horizon.js");
horizonBackground();
