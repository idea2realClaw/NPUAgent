#import <Foundation/Foundation.h>

NS_ASSUME_NONNULL_BEGIN

/// Thin Objective-C++ facade over the C wrapper in llama_ios.cpp.
@interface LlamaEngineBridge : NSObject

+ (BOOL)startWithModel:(NSString *)modelPath
                mmproj:(NSString *)mmprojPath
           contextSize:(NSInteger)contextSize
               modelId:(NSString *)modelId
                  port:(NSInteger)port;

+ (void)stop;
+ (BOOL)isRunning;
+ (NSInteger)exitCode;

@end

NS_ASSUME_NONNULL_END
