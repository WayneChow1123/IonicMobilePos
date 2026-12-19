import { Capacitor, registerPlugin } from '@capacitor/core';

export interface BackgroundSyncResults {
  completedIds: string[];
  newIdMap: Record<string, number>;
  syncedInvoices: Record<string, number>;
  failedTasks: Record<string, { retryCount: number; lastError?: string; status?: 'pending' | 'failed' }>;
  lastSyncAt: number;
  lastError?: string;
}

export interface BackgroundSyncPluginInterface {
  updateQueueSnapshot(options: {
    baseUrl: string;
    deviceId: string;
    tasks: any[];
    idMap: Record<string, number>;
  }): Promise<{ scheduled: boolean; count: number }>;
  schedule(): Promise<{ scheduled: boolean }>;
  consumeResults(): Promise<BackgroundSyncResults>;
}

const NativeBackgroundSync = registerPlugin<BackgroundSyncPluginInterface>('BackgroundSync');

export const isNativeBackgroundSyncAvailable = (): boolean => {
  return Capacitor.isNativePlatform() && Capacitor.getPlatform() === 'android';
};

export const BackgroundSync = NativeBackgroundSync;
