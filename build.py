from pathlib import Path
import zipfile,subprocess,os,re,json,tempfile,sys,shutil
import argparse
from build_artifacts import resolve_build_artifacts
parser=argparse.ArgumentParser()
parser.add_argument('--sdk',required=True,type=Path)
parser.add_argument('--ndk',default=None,type=Path,help='Path to Android NDK (default: newest under <sdk>/ndk/)')
parser.add_argument('--gradle-cache',type=Path,default=Path.home()/'.gradle/caches/modules-2/files-2.1')
parser.add_argument('--cmake',type=Path,default=None,help='Path to CMake executable (if not on PATH or in SDK)')
parser.add_argument('--jdk-bin',type=Path,default=None)
parser.add_argument('--output-dir',type=Path,default=None,help='Directory for the plugin ZIP (default: project root)')
parser.add_argument('--usb-adpf',action=argparse.BooleanOptionalAction,default=True,help='Enable Android performance hints for the USB event thread')
parser.add_argument('--usb-window',choices=['default','32x16','16x16','8x16','8x8'],default='default',
                    help='Experimental 8000 Hz explicit feedback OUT packets x requests')
parser.add_argument('--usb-single-plan',action='store_true',help='Use original per-packet feedback locking for comparison')
args=parser.parse_args()
root=Path(__file__).resolve().parent
manifest=json.loads((root/'plugin.json').read_text(encoding='utf8'))
source=root/'src'
java_sources=sorted(source.rglob('*.java'))
kotlin_sources=sorted(source.rglob('*.kt'))
cache=args.gradle_cache
out=(root/'build').resolve();out.mkdir(exist_ok=True)
refs,bundled_jars,compiler,compose=resolve_build_artifacts(root,cache,out)
sdk=args.sdk
ndk=args.ndk
if ndk is None:
 ndk_root=sdk/'ndk'
 ndk_candidates=sorted([p for p in ndk_root.iterdir() if p.is_dir()]) if ndk_root.is_dir() else []
 if not ndk_candidates:
  raise SystemExit(f'Missing Android NDK under {ndk_root}; pass --ndk')
 ndk=ndk_candidates[-1]
prebuilt_root=ndk/'toolchains/llvm/prebuilt'
host_tag='windows-x86_64' if os.name=='nt' else ('darwin-x86_64' if sys.platform=='darwin' else 'linux-x86_64')
llvm_bin=prebuilt_root/host_tag/'bin'
if not llvm_bin.is_dir():
 llvm_bin=next(prebuilt_root.iterdir())/'bin'
exe_suffix='.exe' if os.name=='nt' else ''
strip_bin=llvm_bin/('llvm-strip'+exe_suffix)
cmake_path=shutil.which('cmake')
if args.cmake is not None:
 cmake_bin=args.cmake.resolve()
elif cmake_path:
 cmake_bin=Path(cmake_path)
else:
 cmake_candidates=sorted((sdk/'cmake').glob('*/bin/cmake'+exe_suffix))
 if not cmake_candidates:
  raise SystemExit("Missing CMake; install it, put it on PATH, or pass --cmake")
 cmake_bin=cmake_candidates[-1].resolve()
ninja_path=shutil.which('ninja') or cmake_bin.with_name('ninja'+exe_suffix)
native_libs=[]
for abi in ('arm64-v8a','armeabi-v7a'):
 abi_dir=out/'native'/abi
 abi_dir.mkdir(parents=True,exist_ok=True)
 native_build=abi_dir/'cmake'
 so_path=abi_dir/'libaudioenhancer_usb.so'
 subprocess.run([str(cmake_bin),'-S',str(root/'native'),'-B',str(native_build),'-G','Ninja',
                 f'-DCMAKE_MAKE_PROGRAM={ninja_path}',f"-DCMAKE_TOOLCHAIN_FILE={ndk.resolve() / 'build' / 'cmake' / 'android.toolchain.cmake'}",
                 f'-DANDROID_ABI={abi}','-DANDROID_PLATFORM=android-26','-DANDROID_STL=c++_static',
                 f'-DAE_USB_WINDOW={args.usb_window}',f'-DAE_USB_ADPF={int(args.usb_adpf)}',
                 f'-DAE_USB_BATCH={int(not args.usb_single_plan)}',
                 '-DCMAKE_BUILD_TYPE=Release',f'-DCMAKE_LIBRARY_OUTPUT_DIRECTORY={abi_dir}'],check=True)
 subprocess.run([str(cmake_bin),'--build',str(native_build),'--parallel'],check=True)
 subprocess.run([str(strip_bin),'--strip-unneeded',str(so_path)],check=True)
 native_libs.append((abi,so_path))
android=sdk/'platforms/android-37.0/android.jar'
sdkjar=root/'lib/ampp-plugin-api-v2.jar'
refs+=[android,sdkjar]
jdk=args.jdk_bin if args.jdk_bin is not None else Path(__import__('shutil').which('javac')).parent
classes_directory=tempfile.TemporaryDirectory(prefix='compile-',dir=out)
classes=Path(classes_directory.name)
cp=os.pathsep.join(map(str,refs))
def run(args):
 argfile=out/'args.txt';argfile.write_text('\n'.join('"'+str(a).replace('\\','/').replace('"','\\"')+'"' for a in args),encoding='utf8')
 subprocess.run([str(jdk/('java'+exe_suffix)),'@'+str(argfile)],check=True)
run(['-Xmx2g','-cp',os.pathsep.join([str(compiler),cp]),'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler','-no-stdlib','-no-reflect','-jvm-target','21','-Xno-param-assertions','-Xno-call-assertions','-Xno-receiver-assertions','-Xplugin='+str(compose),'-P','plugin:androidx.compose.compiler.plugins.kotlin:sourceInformation=false','-classpath',cp,'-d',str(classes),*map(str,kotlin_sources),*map(str,java_sources)])
javac_args=out/'javac.txt';javac_args.write_text('\n'.join('"'+str(a).replace('\\','/')+'"' for a in ['--release','21','-encoding','UTF-8','-cp',str(classes)+os.pathsep+cp,'-d',str(classes),*map(str,java_sources)]),encoding='utf8')
subprocess.run([str(jdk/('javac'+exe_suffix)),'@'+str(javac_args)],check=True)
def archive_bytes(z,name,data,compression=zipfile.ZIP_DEFLATED):
 info=zipfile.ZipInfo(name,date_time=(1980,1,1,0,0,0))
 info.create_system=3
 info.external_attr=0o100644<<16
 z.writestr(info,data,compress_type=compression,compresslevel=9 if compression==zipfile.ZIP_DEFLATED else None)

def archive_file(z,path,name,text=False,compression=zipfile.ZIP_DEFLATED):
 data=path.read_bytes()
 if text:data=data.replace(b"\r\n",b"\n")
 archive_bytes(z,name,data,compression)

with zipfile.ZipFile(out/'plugin.jar','w') as z:
 written=set()
 for f in sorted(classes.rglob('*.class')):
  rel=f.relative_to(classes).as_posix()
  archive_file(z,f,rel,compression=zipfile.ZIP_STORED);written.add(rel)
 for jar in bundled_jars:
  with zipfile.ZipFile(jar) as src_jar:
   for info in sorted(src_jar.infolist(),key=lambda e:e.filename):
    if info.filename.startswith('ai/onnxruntime/') and info.filename.endswith('.class') and info.filename not in written:
     archive_bytes(z,info.filename,src_jar.read(info.filename),zipfile.ZIP_STORED);written.add(info.filename)
r8_jar=out/'code-raw.jar'
r8_libs=[f for f in refs if f not in bundled_jars]
run(['-Xmx2g','-cp',str(sdk/'build-tools/37.0.0/lib/d8.jar'),'com.android.tools.r8.R8','--release','--min-api','26','--pg-conf',str(root/'proguard-rules.pro'),*[v for f in r8_libs for v in ('--lib',str(f))],'--output',str(r8_jar),str(out/'plugin.jar')])
with zipfile.ZipFile(r8_jar) as src, zipfile.ZipFile(out/'code.jar','w',zipfile.ZIP_DEFLATED,compresslevel=9) as dst:
 for entry in sorted(src.infolist(), key=lambda e: e.filename):
  if re.fullmatch(r'classes(?:[2-9]|[1-9][0-9]+)?\.dex', entry.filename):
   archive_bytes(dst,entry.filename,src.read(entry.filename))
destination=args.output_dir or root
destination.mkdir(parents=True,exist_ok=True)
with zipfile.ZipFile(destination/('AudioEnhancer-'+manifest['versionName']+'.zip'),'w',zipfile.ZIP_DEFLATED,compresslevel=9) as z:
 archive_file(z,root/'plugin.json','plugin.json',text=True);archive_file(z,out/'code.jar','code.jar');archive_file(z,root/'LICENSE','assets/licenses/LICENSE',text=True);archive_file(z,root/'THIRD_PARTY_NOTICES.md','assets/licenses/THIRD_PARTY_NOTICES.md',text=True);archive_file(z,root/'vendor/onnxruntime/LICENSE','assets/licenses/ONNXRUNTIME-MIT.txt',text=True)
 vendor = root / "vendor" / "neriplayer"
 for name,relative in {
     "NERIPLAYER-USB-GPL-3.0.txt":"LICENSE",
     "NERIPLAYER-USB-LIBUSB-LGPL-2.1.txt":"libusb-LGPL-2.1.txt",
     "NERIPLAYER-USB-NATIVE-LICENSE.md":"modules/native/src/main/cpp/README.md",
 }.items():
  archive_file(z,vendor/relative,"assets/licenses/" + name,text=True)
 for abi,so_path in native_libs:
  archive_file(z,so_path,f'lib/{abi}/{so_path.name}')
print('BUILT')
