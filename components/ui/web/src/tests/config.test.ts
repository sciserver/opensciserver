import { describe, expect, it } from 'vitest';
import { VOLUME_ACTION_DISPLAY, VOLUME_ACTIONS } from '../config/files';

describe('volume actions', () => {
  it('have a label and a tooltip sentence each', () => {
    expect(Object.keys(VOLUME_ACTION_DISPLAY).sort()).toEqual([...VOLUME_ACTIONS].sort());
    for (const action of VOLUME_ACTIONS) {
      expect(VOLUME_ACTION_DISPLAY[action].label).not.toBe('');
      expect(VOLUME_ACTION_DISPLAY[action].description).toMatch(/^You can /);
    }
  });

  it('show the grant action as "Share"', () => {
    expect(VOLUME_ACTION_DISPLAY.grant.label).toBe('Share');
  });
});
