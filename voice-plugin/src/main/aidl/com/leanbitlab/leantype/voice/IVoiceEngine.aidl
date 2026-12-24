package com.leanbitlab.leantype.voice;

import com.leanbitlab.leantype.voice.IVoiceCallback;
import com.leanbitlab.leantype.voice.VoiceEngineInfo;
import com.leanbitlab.leantype.voice.ModelState;
import com.leanbitlab.leantype.voice.ModelImportRequest;
import com.leanbitlab.leantype.voice.VoiceSessionConfig;
import android.os.ParcelFileDescriptor;

interface IVoiceEngine {
    VoiceEngineInfo getInfo();
    ModelState getModelState(String engineType);
    oneway void importModel(in ModelImportRequest request);
    void unloadModel(String engineType);
    void deleteModel(String engineType);
    void startSession(
        in VoiceSessionConfig config,
        in ParcelFileDescriptor audioInput,
        IVoiceCallback callback
    );
    void stopSession();
    void cancelSession();
    void release();
    // Keystone background dictation: the plugin captures with its own
    // microphone as a foreground service, so the recording survives the
    // keyboard closing. Finals the keyboard could not receive are held
    // and flushed to the callback given to attachBackgroundCallback.
    void startBackgroundSession(in VoiceSessionConfig config, IVoiceCallback callback);
    void stopBackgroundSession();
    void cancelBackgroundSession();
    void detachBackgroundCallback();
    void attachBackgroundCallback(IVoiceCallback callback);
    boolean isBackgroundSessionActive();
    // Keystone diagnostics: the keyboard leaves its testimony in the
    // plugin's journal, the one log its owner can photograph. Appended
    // last so every earlier transaction code keeps its number.
    oneway void noteFromKeyboard(String note);
}
