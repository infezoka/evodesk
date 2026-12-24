package ts.car.cluster.common;

import ts.car.cluster.common.IClusterCommCallback;

// Порядок методов = коды транзакций штатного Stub (сверено со штатным Proxy):
// 1 sendCommand (oneway), 2 registerCallback, 3 unregisterCallback,
// 4 registerCallback2, 5 unregisterCallback2. Менять порядок нельзя.
interface IClusterCommService {
    oneway void sendCommand(int commandId, in Bundle bundle);
    boolean registerCallback(int cmdMask, IClusterCommCallback cb);
    boolean unregisterCallback(int cmdMask, IClusterCommCallback cb);
    boolean registerCallback2(int cmdMask, IClusterCommCallback cb, int appType);
    boolean unregisterCallback2(int cmdMask, IClusterCommCallback cb, int appType);
}
