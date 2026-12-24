package ts.car.cluster.common;

// Штатный Proxy: транзакция 1, FLAG_ONEWAY.
oneway interface IClusterCommCallback {
    void onReceiveCommand(in Bundle bundle);
}
