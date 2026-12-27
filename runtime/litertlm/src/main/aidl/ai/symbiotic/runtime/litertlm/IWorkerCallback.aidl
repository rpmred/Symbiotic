package ai.symbiotic.runtime.litertlm;

oneway interface IWorkerCallback {
  void onDelta(String text);
  void onDone(String resultJson);
  void onCancelled();
  void onError(String message, boolean outOfMemory);
}
