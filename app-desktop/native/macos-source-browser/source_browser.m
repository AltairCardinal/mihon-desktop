#import <AppKit/AppKit.h>
#import <Network/Network.h>
#import <QuartzCore/QuartzCore.h>
#import <WebKit/WebKit.h>
#ifdef MIHON_BROWSER_TEST_TLS
#import <Security/Security.h>
#endif
#include <dlfcn.h>
#include <jawt.h>
#include <jawt_md.h>

#define BRIDGE(name) Java_mihon_desktop_platform_browser_MacSourceBrowserBridge_##name
#define COOKIE_LIMIT 4096

#ifdef MIHON_BROWSER_TEST_TLS
static NSData *testRoot;
#endif

@interface SourceBrowser : NSObject <WKNavigationDelegate>
@property(nonatomic, strong) WKWebView *view;
@property(nonatomic, weak) NSView *parent;
@property(nonatomic, strong) WKWebsiteDataStore *store;
@property(nonatomic, strong) WKHTTPCookieStore *cookies;
@property(nonatomic) jint navigations;
@property(nonatomic) uint32_t backRequests;
@property(nonatomic, strong) id keyMonitor;
@property(nonatomic) BOOL failed;
@property(nonatomic) BOOL policyFailed;
@property(nonatomic) BOOL cookieOperation;
@end

@implementation SourceBrowser

- (void)observeHistoryShortcut {
    __weak SourceBrowser *owner = self;
    self.keyMonitor = [NSEvent addLocalMonitorForEventsMatchingMask:NSEventMaskKeyDown handler:^NSEvent *(NSEvent *event) {
        SourceBrowser *host = owner;
        WKWebView *view = host.view;
        NSWindow *window = view.window;
        if (!window.isKeyWindow || event.window != window || view.isHiddenOrHasHiddenAncestor) return event;
        NSResponder *responder = window.firstResponder;
        if (![responder isKindOfClass:NSView.class] || ![(NSView *)responder isDescendantOf:view]) return event;
        NSEventModifierFlags modifiers = NSEventModifierFlagOption | NSEventModifierFlagShift |
            NSEventModifierFlagControl | NSEventModifierFlagCommand;
        if ((event.modifierFlags & modifiers) != NSEventModifierFlagOption) return event;
        NSString *characters = event.charactersIgnoringModifiers;
        if (characters.length != 1 || [characters characterAtIndex:0] != NSLeftArrowFunctionKey) return event;
        // The session owns history, including the return at its start and all request admission checks.
        if (!event.isARepeat) host.backRequests += 1;
        return nil;
    }];
}

#ifdef MIHON_BROWSER_TEST_TLS
- (void)webView:(WKWebView *)view didReceiveAuthenticationChallenge:(NSURLAuthenticationChallenge *)challenge
    completionHandler:(void (^)(NSURLSessionAuthChallengeDisposition, NSURLCredential *))complete {
    NSURLProtectionSpace *space = challenge.protectionSpace;
    SecTrustRef trust = space.serverTrust;
    if (trust && testRoot && [space.host isEqualToString:@"mihon-source-browser-fixture.local"] &&
        [space.authenticationMethod isEqualToString:NSURLAuthenticationMethodServerTrust]) {
        id root = CFBridgingRelease(SecCertificateCreateWithData(NULL, (__bridge CFDataRef)testRoot));
        if (root &&
            SecTrustSetAnchorCertificates(trust, (__bridge CFArrayRef)@[root]) == errSecSuccess &&
            SecTrustSetAnchorCertificatesOnly(trust, true) == errSecSuccess &&
            SecTrustEvaluateWithError(trust, NULL)) {
            complete(NSURLSessionAuthChallengeUseCredential, [NSURLCredential credentialForTrust:trust]);
            return;
        }
    }
    complete(NSURLSessionAuthChallengePerformDefaultHandling, nil);
}
#endif

- (void)webView:(WKWebView *)view decidePolicyForNavigationAction:(WKNavigationAction *)action
    decisionHandler:(void (^)(WKNavigationActionPolicy))decision {
    NSURL *url = action.request.URL;
    NSString *scheme = url.scheme.lowercaseString;
    if (url.user.length || url.password.length) {
        self.policyFailed = YES;
        decision(WKNavigationActionPolicyCancel);
    } else if (([scheme isEqualToString:@"http"] || [scheme isEqualToString:@"https"]) &&
               url.host.length && action.targetFrame) {
        decision(WKNavigationActionPolicyAllow);
    } else {
        decision(WKNavigationActionPolicyCancel);
    }
}

- (void)webView:(WKWebView *)view didFinishNavigation:(WKNavigation *)navigation {
    self.navigations += 1;
}

- (void)webView:(WKWebView *)view didFailNavigation:(WKNavigation *)navigation withError:(NSError *)error {
    if (error.code != NSURLErrorCancelled) self.failed = YES;
}

- (void)webView:(WKWebView *)view didFailProvisionalNavigation:(WKNavigation *)navigation withError:(NSError *)error {
    [self webView:view didFailNavigation:navigation withError:error];
}

- (void)webViewWebContentProcessDidTerminate:(WKWebView *)view {
    self.failed = YES;
}

@end

static jboolean (*getAWT)(JNIEnv *, JAWT *);

static void onMain(dispatch_block_t operation) {
    if (NSThread.isMainThread) operation();
    else dispatch_sync(dispatch_get_main_queue(), operation);
}

#ifdef MIHON_BROWSER_TEST_TLS
JNIEXPORT void JNICALL Java_mihon_desktop_network_MacSourceBrowserTestTls_pin(
    JNIEnv *env, jobject self, jbyteArray certificate
) {
    jsize size = certificate ? (*env)->GetArrayLength(env, certificate) : 0;
    if (size <= 0 || size > 16384) return;
    NSMutableData *bytes = [NSMutableData dataWithLength:(NSUInteger)size];
    (*env)->GetByteArrayRegion(env, certificate, 0, size, bytes.mutableBytes);
    if (!(*env)->ExceptionCheck(env)) onMain(^{ testRoot = [bytes copy]; });
}
#endif

static NSString *fromJava(JNIEnv *env, jstring input) {
    if (!input) return nil;
    const jchar *chars = (*env)->GetStringChars(env, input, NULL);
    if (!chars) return nil;
    NSString *value = [NSString stringWithCharacters:chars length:(NSUInteger)(*env)->GetStringLength(env, input)];
    (*env)->ReleaseStringChars(env, input, chars);
    return value;
}

static jstring toJava(JNIEnv *env, NSString *value) {
    if (!value) return NULL;
    NSUInteger size = value.length;
    NSMutableData *chars = [NSMutableData dataWithLength:sizeof(jchar) * size];
    [value getCharacters:chars.mutableBytes range:NSMakeRange(0, size)];
    return (*env)->NewString(env, chars.bytes, (jsize)size);
}

static SourceBrowser *browser(jlong handle) {
    return (__bridge SourceBrowser *)(void *)(intptr_t)handle;
}

JNIEXPORT jboolean JNICALL BRIDGE(initialize)(JNIEnv *env, jobject self, jstring jawtPath) {
    @autoreleasepool {
        if (getAWT) return JNI_TRUE;
        NSString *path = fromJava(env, jawtPath);
        if (!path) return JNI_FALSE;
        void *library = dlopen(path.fileSystemRepresentation, RTLD_LOCAL | RTLD_NOW);
        if (!library) return JNI_FALSE;
        void *symbol = dlsym(library, "JAWT_GetAWT");
        if (!symbol) {
            dlclose(library);
            return JNI_FALSE;
        }
        getAWT = symbol;
        return JNI_TRUE;
    }
}

JNIEXPORT jlong JNICALL BRIDGE(create)(JNIEnv *env, jobject self, jstring userAgent,
                                      jstring proxyHost, jint proxyPort) {
    @autoreleasepool {
        NSString *agent = fromJava(env, userAgent);
        NSString *proxy = fromJava(env, proxyHost);
        if (!agent.length) return 0;
        if (!proxy.length || proxyPort < 1 || proxyPort > 65535) return -1;
        __block SourceBrowser *opened;
        __block BOOL rejected = NO;
        onMain(^{
            WKWebsiteDataStore *store = [WKWebsiteDataStore nonPersistentDataStore];
            char port[8];
            snprintf(port, sizeof(port), "%d", proxyPort);
            nw_endpoint_t endpoint = nw_endpoint_create_host(proxy.UTF8String, port);
            nw_proxy_config_t config = endpoint ? nw_proxy_config_create_http_connect(endpoint, nil) : nil;
            if (!config) {
                rejected = YES;
                return;
            }
            nw_proxy_config_set_failover_allowed(config, false);
            store.proxyConfigurations = @[config];
            WKWebViewConfiguration *configuration = [WKWebViewConfiguration new];
            configuration.websiteDataStore = store;
            SourceBrowser *host = [SourceBrowser new];
            host.store = store;
            host.cookies = store.httpCookieStore;
            host.view = [[WKWebView alloc] initWithFrame:NSZeroRect configuration:configuration];
            host.view.customUserAgent = agent;
            host.view.navigationDelegate = host;
            host.view.hidden = YES;
            [host observeHistoryShortcut];
            opened = host;
        });
        if (rejected) return -1;
        return (jlong)(intptr_t)(__bridge_retained void *)opened;
    }
}

JNIEXPORT jlong JNICALL BRIDGE(createCookieProjection)(JNIEnv *env, jobject self) {
    @autoreleasepool {
        __block SourceBrowser *owner;
        onMain(^{
            owner = [SourceBrowser new];
            owner.store = [WKWebsiteDataStore nonPersistentDataStore];
            owner.cookies = owner.store.httpCookieStore;
        });
        return (jlong)(intptr_t)(__bridge_retained void *)owner;
    }
}

static id<JAWT_SurfaceLayers> canvasLayers(JNIEnv *env, jobject canvas) {
    if (!getAWT) return nil;
    JAWT awt = {.version = JAWT_VERSION_9};
    if (!getAWT(env, &awt)) return nil;
    JAWT_DrawingSurface *surface = awt.GetDrawingSurface(env, canvas);
    if (!surface) return nil;
    if (surface->Lock(surface) & JAWT_LOCK_ERROR) {
        awt.FreeDrawingSurface(surface);
        return nil;
    }
    JAWT_DrawingSurfaceInfo *info = surface->GetDrawingSurfaceInfo(surface);
    id<JAWT_SurfaceLayers> layers = info ? (__bridge id<JAWT_SurfaceLayers>)info->platformInfo : nil;
    if (info) surface->FreeDrawingSurfaceInfo(info);
    surface->Unlock(surface);
    awt.FreeDrawingSurface(surface);
    return layers;
}

JNIEXPORT jboolean JNICALL BRIDGE(attach)(JNIEnv *env, jobject self, jlong handle, jobject canvas,
                                         jint x, jint y, jint width, jint height, jboolean showing) {
    @autoreleasepool {
        id<JAWT_SurfaceLayers> layers = canvasLayers(env, canvas);
        if (!layers) return JNI_FALSE;
        SourceBrowser *host = browser(handle);
        __block BOOL attached = NO;
        onMain(^{
            CALayer *layer = layers.windowLayer;
            if (!layer || !host.view) return;
            NSView *parent = nil;
            for (NSWindow *window in NSApp.windows) {
                if (window.contentView.layer != layer) continue;
                if (parent) return;
                parent = window.contentView;
            }
            if (!parent || (host.parent && host.parent != parent)) return;
            host.parent = parent;
            NSRect bounds = parent.bounds;
            CGFloat left = NSMinX(bounds) + x;
            CGFloat top = parent.isFlipped ? NSMinY(bounds) + y : NSMaxY(bounds) - y - height;
            host.view.frame = NSMakeRect(left, top, MAX(0, width), MAX(0, height));
            host.view.hidden = !showing || width <= 0 || height <= 0;
            if (host.view.superview != parent) [parent addSubview:host.view];
            attached = host.view.window == parent.window;
        });
        return attached;
    }
}

// The JVM makes a synchronous call from a non-AppKit thread. The global reference lives
// through the admission callback only, and the lease is read again after the native queue.
static BOOL admit(JavaVM *vm, jobject permission, jmethodID method) {
    JNIEnv *env = NULL;
    jint state = (*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_8);
    if (state == JNI_EDETACHED && (*vm)->AttachCurrentThreadAsDaemon(vm, (void **)&env, NULL) != JNI_OK) return NO;
    if (state != JNI_OK && state != JNI_EDETACHED) return NO;
    BOOL allowed = (*env)->CallBooleanMethod(env, permission, method);
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
        allowed = NO;
    }
    if (state == JNI_EDETACHED) (*vm)->DetachCurrentThread(vm);
    return allowed;
}

static BOOL withAdmission(JNIEnv *env, jobject permission, BOOL (^body)(BOOL (^allowed)(void))) {
    if (!permission) return NO;
    JavaVM *vm;
    if ((*env)->GetJavaVM(env, &vm) != JNI_OK) return NO;
    jclass cls = (*env)->GetObjectClass(env, permission);
    if (!cls) return NO;
    jmethodID method = (*env)->GetMethodID(env, cls, "allowed", "()Z");
    (*env)->DeleteLocalRef(env, cls);
    if (!method) return NO;
    jobject global = (*env)->NewGlobalRef(env, permission);
    if (!global) return NO;
    BOOL result = body(^BOOL{ return admit(vm, global, method); });
    (*env)->DeleteGlobalRef(env, global);
    return result;
}

JNIEXPORT jboolean JNICALL BRIDGE(navigate)(JNIEnv *env, jobject self, jlong handle, jstring target,
                                           jobject permission) {
    @autoreleasepool {
        NSURL *url = [NSURL URLWithString:fromJava(env, target) ?: @""];
        SourceBrowser *host = browser(handle);
        return withAdmission(env, permission, ^BOOL(BOOL (^allowed)(void)) {
            __block BOOL started = NO;
            onMain(^{
                if (!host.view || !url || !allowed()) return;
                host.failed = NO;
                started = [host.view loadRequest:[NSURLRequest requestWithURL:url]] != nil;
            });
            return started;
        });
    }
}

JNIEXPORT jint JNICALL BRIDGE(goBack)(JNIEnv *env, jobject self, jlong handle, jobject permission) {
    @autoreleasepool {
        SourceBrowser *host = browser(handle);
        __block jint result = -1;
        withAdmission(env, permission, ^BOOL(BOOL (^allowed)(void)) {
            onMain(^{
                if (!host.view || !allowed() || host.policyFailed) return;
                if (!host.view.canGoBack) {
                    result = 0;
                    return;
                }
                host.failed = NO;
                if ([host.view goBack]) result = 1;
            });
            return YES;
        });
        return result;
    }
}

JNIEXPORT jintArray JNICALL BRIDGE(status)(JNIEnv *env, jobject self, jlong handle) {
    @autoreleasepool {
        SourceBrowser *host = browser(handle);
        __block jint navigations, failed, policy, backRequests;
        onMain(^{
            navigations = host.navigations;
            failed = host.failed;
            policy = host.policyFailed;
            backRequests = (jint)host.backRequests;
        });
        jint values[] = {navigations, failed, policy, backRequests};
        jintArray result = (*env)->NewIntArray(env, 4);
        if (result) (*env)->SetIntArrayRegion(env, result, 0, 4, values);
        return result;
    }
}

JNIEXPORT void JNICALL BRIDGE(focus)(JNIEnv *env, jobject self, jlong handle, jobject permission) {
    @autoreleasepool {
        SourceBrowser *host = browser(handle);
        withAdmission(env, permission, ^BOOL(BOOL (^allowed)(void)) {
            onMain(^{
                NSWindow *window = host.view.window;
                if (!host.view.hidden && window.isKeyWindow && allowed()) [window makeFirstResponder:host.view];
            });
            return YES;
        });
    }
}

static NSString *cookieJSON(NSArray<NSHTTPCookie *> *cookies) {
    if (cookies.count > COOKIE_LIMIT) return nil;
    NSMutableArray *result = [NSMutableArray arrayWithCapacity:cookies.count];
    for (NSHTTPCookie *cookie in cookies) {
        NSDate *expiry = cookie.isSessionOnly ? nil : cookie.expiresDate;
        [result addObject:@{
            @"name": cookie.name, @"value": cookie.value, @"domain": cookie.domain, @"path": cookie.path,
            @"expiresAt": expiry ? @((long long)(expiry.timeIntervalSince1970 * 1000)) : NSNull.null,
            @"secure": @(cookie.secure), @"httpOnly": @(cookie.HTTPOnly),
            @"sameSite": cookie.sameSitePolicy ?: NSNull.null
        }];
    }
    NSData *data = [NSJSONSerialization dataWithJSONObject:result options:0 error:nil];
    if (!data || data.length > 4 * 1024 * 1024) return nil;
    return [[NSString alloc] initWithData:data encoding:NSUTF8StringEncoding];
}

JNIEXPORT jstring JNICALL BRIDGE(readCookies)(JNIEnv *env, jobject self, jlong handle) {
    @autoreleasepool {
        SourceBrowser *host = browser(handle);
        if (NSThread.isMainThread) return NULL;
        dispatch_semaphore_t done = dispatch_semaphore_create(0);
        __block NSString *result;
        dispatch_async(dispatch_get_main_queue(), ^{
            if (!host.cookies || host.cookieOperation) {
                dispatch_semaphore_signal(done);
                return;
            }
            [host.cookies getAllCookies:^(NSArray<NSHTTPCookie *> *cookies) {
                result = cookieJSON(cookies);
                dispatch_semaphore_signal(done);
            }];
        });
        if (dispatch_semaphore_wait(done, dispatch_time(DISPATCH_TIME_NOW, 5 * NSEC_PER_SEC))) return NULL;
        return toJava(env, result);
    }
}

static BOOL matchesCookie(NSHTTPCookie *cookie, NSDictionary *key) {
    return [cookie.name isEqualToString:key[@"name"]] && [cookie.path isEqualToString:key[@"path"]] &&
           [cookie.domain caseInsensitiveCompare:key[@"domain"]] == NSOrderedSame;
}

JNIEXPORT jboolean JNICALL BRIDGE(mutateCookie)(JNIEnv *env, jobject self, jlong handle, jstring payload,
                                               jboolean deleting, jobject permission) {
    @autoreleasepool {
        if (NSThread.isMainThread) return JNI_FALSE;
        NSString *input = fromJava(env, payload);
        NSData *bytes = [input dataUsingEncoding:NSUTF8StringEncoding];
        if (!bytes.length || bytes.length > 32768) return JNI_FALSE;
        id payloadObject = [NSJSONSerialization JSONObjectWithData:bytes options:0 error:nil];
        if (![payloadObject isKindOfClass:NSDictionary.class]) return JNI_FALSE;
        NSDictionary *key = payloadObject;
        SourceBrowser *host = browser(handle);
        return withAdmission(env, permission, ^BOOL(BOOL (^allowed)(void)) {
            dispatch_semaphore_t done = dispatch_semaphore_create(0);
            NSLock *admissionLock = [NSLock new];
            __block BOOL retired = NO;
            __block BOOL result = NO;
            BOOL (^admitWrite)(dispatch_block_t) = ^BOOL(dispatch_block_t write) {
                [admissionLock lock];
                BOOL current = !retired && allowed();
                if (current && write) write();
                [admissionLock unlock];
                return current;
            };
            void (^finish)(BOOL) = ^(BOOL success) {
                host.cookieOperation = NO;
                result = success;
                dispatch_semaphore_signal(done);
            };
            dispatch_async(dispatch_get_main_queue(), ^{
                if (!host.cookies || host.cookieOperation || !admitWrite(nil)) {
                    dispatch_semaphore_signal(done);
                    return;
                }
                host.cookieOperation = YES;
                if (deleting) {
                    [host.cookies getAllCookies:^(NSArray<NSHTTPCookie *> *cookies) {
                        NSHTTPCookie *match;
                        for (NSHTTPCookie *cookie in cookies) {
                            if (matchesCookie(cookie, key)) {
                                if (match) {
                                    finish(NO);
                                    return;
                                }
                                match = cookie;
                            }
                        }
                        if (!match) {
                            finish(admitWrite(nil));
                            return;
                        }
                        if (!admitWrite(^{ [host.cookies deleteCookie:match completionHandler:^{ finish(YES); }]; })) {
                            finish(NO);
                        }
                    }];
                } else {
                    NSURL *url = [NSURL URLWithString:key[@"url"] ?: @""];
                    NSArray *candidates = url ? [NSHTTPCookie cookiesWithResponseHeaderFields:
                        @{@"Set-Cookie": key[@"header"] ?: @""} forURL:url] : @[];
                    NSHTTPCookie *cookie = candidates.count == 1 ? candidates.firstObject : nil;
                    if (!cookie || !matchesCookie(cookie, key) ||
                        !admitWrite(^{ [host.cookies setCookie:cookie completionHandler:^{ finish(YES); }]; })) {
                        finish(NO);
                    }
                }
            });
            BOOL complete = !dispatch_semaphore_wait(done, dispatch_time(DISPATCH_TIME_NOW, 5 * NSEC_PER_SEC));
            [admissionLock lock];
            retired = YES;
            [admissionLock unlock];
            return complete && result;
        });
    }
}

JNIEXPORT jboolean JNICALL BRIDGE(close)(JNIEnv *env, jobject self, jlong handle) {
    @autoreleasepool {
        SourceBrowser *host = browser(handle);
        __block BOOL closed = NO;
        onMain(^{
            if (host.cookieOperation) return;
            if (host.keyMonitor) {
                [NSEvent removeMonitor:host.keyMonitor];
                host.keyMonitor = nil;
            }
            [host.view stopLoading];
            host.view.navigationDelegate = nil;
            [host.view removeFromSuperview];
            host.view = nil;
            host.cookies = nil;
            host.store = nil;
            host.parent = nil;
            closed = YES;
        });
        if (closed) CFRelease((__bridge CFTypeRef)host);
        return closed;
    }
}
