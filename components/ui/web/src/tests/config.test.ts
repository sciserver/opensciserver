import { describe, expect, it } from 'vitest';
import { VOLUME_ACTION_DISPLAY, VOLUME_ACTIONS } from '../config/files';

describe('volume actions', () => {
  it('have a label and an icon each, shared by the access column and the sharing dialog', () => {
    expect(Object.keys(VOLUME_ACTION_DISPLAY).sort()).toEqual([...VOLUME_ACTIONS].sort());
    for (const action of VOLUME_ACTIONS) {
      expect(VOLUME_ACTION_DISPLAY[action].label).not.toBe('');
      expect(VOLUME_ACTION_DISPLAY[action].icon).not.toBe('');
    }
  });

  it('use a different icon for each action', () => {
    expect(new Set(VOLUME_ACTIONS.map((action) => VOLUME_ACTION_DISPLAY[action].icon)).size).toBe(VOLUME_ACTIONS.length);
  });
});
