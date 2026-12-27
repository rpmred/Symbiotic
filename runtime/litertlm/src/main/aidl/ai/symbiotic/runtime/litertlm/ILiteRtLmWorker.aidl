package ai.symbiotic.runtime.litertlm;

import ai.symbiotic.runtime.litertlm.IWorkerCallback;

/** Text and settings cross as JSON. Model weights are read from the application's own files. */
interface ILiteRtLmWorker {
  int pid();
  oneway void load(String requestJson, IWorkerCallback callback);
  oneway void generate(String requestJson, IWorkerCallback callback);
  oneway void cancel(String requestId);
  oneway void unload(String modelId, IWorkerCallback callback);
}
