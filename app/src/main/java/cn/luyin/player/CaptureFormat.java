package cn.luyin.player;

public enum CaptureFormat {
    M4A("M4A / AAC","m4a","audio/mp4",44100,128000),
    AAC("AAC","aac","audio/aac",44100,128000),
    AMR("AMR","amr","audio/amr",8000,12200),
    WAV("WAV / PCM","wav","audio/wav",44100,705600),
    M4A_STEREO("M4A 双声道", M4A, 192000),
    AAC_STEREO("AAC 双声道", AAC, 192000),
    WAV_STEREO("WAV 双声道", WAV, 1536000);
    public final String label,extension,mime;
    public final int sampleRate,bitRate,channels;
    final CaptureFormat container;

    CaptureFormat(String label,String extension,String mime,int sampleRate,int bitRate){
        this.label=label;
        this.extension=extension;
        this.mime=mime;
        this.sampleRate=sampleRate;
        this.bitRate=bitRate;
        channels=1;
        container=this;
    }
    CaptureFormat(String label,CaptureFormat container,int bitRate){
        this.label=label;
        this.container=container;
        this.bitRate=bitRate;
        extension=container.extension;
        mime=container.mime;
        sampleRate=48000;
        channels=2;
    }
    public static CaptureFormat from(String id){try{return valueOf(id);}catch(Exception ignored){return M4A;}}
}
