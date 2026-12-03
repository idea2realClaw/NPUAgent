#import "LlamaEngineBridge.h"

extern "C" bool npuagent_llama_start(const char * model_path,
                                     const char * mmproj_path,
                                     int context_size,
                                     const char * model_id,
                                     int port);
extern "C" void npuagent_llama_stop(void);
extern "C" bool npuagent_llama_running(void);
extern "C" int npuagent_llama_exit_code(void);

@implementation LlamaEngineBridge

+ (BOOL)startWithModel:(NSString *)modelPath
                mmproj:(NSString *)mmprojPath
           contextSize:(NSInteger)contextSize
               modelId:(NSString *)modelId
                  port:(NSInteger)port {
    return npuagent_llama_start(modelPath.UTF8String,
                                mmprojPath.UTF8String,
                                (int)contextSize,
                                modelId.UTF8String,
                                (int)port);
}

+ (void)stop { npuagent_llama_stop(); }
+ (BOOL)isRunning { return npuagent_llama_running(); }
+ (NSInteger)exitCode { return npuagent_llama_exit_code(); }

@end
