/* Runs one shell command as root on the camera side, the way OpenMemories: Tweak does
 * (message 0x94020A to Sony's start service, see ma1co/OpenMemories-Platform, MIT licence).
 * Returns at once; the command reports back through files. No C library needed. */
#include <jni.h>

int osal_valloc_msg_wait(int type, void **addr, int len, int flag);
int osal_snd_msg(int type, void *addr);

#define BOOTIN 0x94020A
#define RUN    0x940005
#define MAX    255
#define SENDER 0x00DC0000   /* what Sony's own test tools use */

/* Sends one message to a part of the camera, see Movie and Encoder. */
JNIEXPORT jint JNICALL Java_io_github_fl0eb_nexwebcam_Setup_send(JNIEnv *env, jclass c, jint to, jbyteArray m)
{
	int len = (*env)->GetArrayLength(env, m), rc;
	void *msg = 0;

	(void)c;
	if (len < 8 || len > MAX)
		return -1000;
	rc = osal_valloc_msg_wait(to, &msg, len, 1);
	if (rc)
		return rc;
	((int *)msg)[-1] = SENDER;
	(*env)->GetByteArrayRegion(env, m, 0, len, (jbyte *)msg);
	return osal_snd_msg(to, msg);
}

JNIEXPORT jint JNICALL Java_io_github_fl0eb_nexwebcam_Setup_run(JNIEnv *env, jclass c, jbyteArray cmd)
{
	int len = (*env)->GetArrayLength(env, cmd), rc;
	void *msg = 0;

	(void)c;
	if (len < 1 || len > MAX)
		return -1000;
	rc = osal_valloc_msg_wait(BOOTIN, &msg, 4 + len + 1, 1);
	if (rc)
		return rc;
	*(int *)msg = RUN;
	(*env)->GetByteArrayRegion(env, cmd, 0, len, (jbyte *)msg + 4);
	((char *)msg)[4 + len] = 0;
	return osal_snd_msg(BOOTIN, msg);  /* the receiver frees it */
}
