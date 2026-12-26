// Flat snapshot of the board state. Only primitives, arrays and float so that
// client apps do not need nested parcelables.
//
// As a request (applyState) the object is a patch:
//   - changedMask selects which fields are used.
//   - pixels / ledCount are not patchable here; use setPixel/setPixels.
package com.pega.ledservice.aidl;

parcelable LedState;
